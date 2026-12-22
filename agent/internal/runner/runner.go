// Package runner runs ansible-playbook for one allow-listed environment,
// without a shell, and streams its output line by line.
package runner

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	"helios-agent/internal/config"
)

// Binary is the program that is executed, looked up on PATH.
const Binary = "ansible-playbook"

// MaxLineBytes is the longest output line passed to logf; longer lines are
// cut and marked. Even if every byte had to be escaped as \u00XX in JSON, a
// line of this length fits into one log request.
const MaxLineBytes = 8 * 1024

// DefaultKillGrace is how long the process group gets between SIGTERM and SIGKILL.
const DefaultKillGrace = 10 * time.Second

// drainTimeout bounds how long Run waits for output after the playbook
// exited, in case a process outside the group still holds the pipe open.
const drainTimeout = 5 * time.Second

const truncatedSuffix = " ...[truncated]"

// Result is the outcome of a run.
type Result int

const (
	// Success means the playbook finished with exit code 0.
	Success Result = iota
	// Failed means the playbook could not be run or exited non-zero.
	Failed
	// Cancelled means the run was stopped on request.
	Cancelled
)

// String returns the lower-case name of the result.
func (r Result) String() string {
	switch r {
	case Success:
		return "success"
	case Failed:
		return "failed"
	case Cancelled:
		return "cancelled"
	}
	return fmt.Sprintf("Result(%d)", int(r))
}

// RunSpec is everything needed to run one job. EnvironmentName and CommitSha
// must already be validated (allow-list key and ^[0-9a-f]{40}$) and Playbook
// resolved inside RepoDir; Environment comes from the agent's own
// configuration.
type RunSpec struct {
	EnvironmentName string
	CommitSha       string
	// RepoDir is the absolute path of the playbook repository clone.
	RepoDir string
	// Playbook is the absolute path of the playbook inside RepoDir.
	Playbook string
	// Inventory is relative to RepoDir.
	Inventory   string
	Environment config.EnvConfig
	// Env holds extra KEY=VALUE entries appended to the agent's environment
	// (for example VAULT_ADDR and VAULT_TOKEN). Never logged.
	Env []string
	// KillGrace overrides DefaultKillGrace when positive.
	KillGrace time.Duration
}

// Args returns the ansible-playbook arguments (without the program name).
func (s RunSpec) Args() []string {
	return []string{
		s.Playbook,
		"-i", filepath.Join(s.RepoDir, s.Inventory),
		"--limit", s.Environment.InventoryGroup,
		"-e", "artifact_ref=" + s.CommitSha,
		"-e", "environment=" + s.EnvironmentName,
	}
}

// Run executes ansible-playbook as described by spec with RepoDir as working
// directory. Each output line (stdout and stderr) is passed to logf from a
// single goroutine. The run is limited by spec.Environment.Timeout; when the
// timeout expires (Failed) or ctx is cancelled (Cancelled), the whole process
// group receives SIGTERM and, after the grace period, SIGKILL. The returned
// error explains every outcome other than Success.
func Run(ctx context.Context, spec RunSpec, logf func(string)) (Result, error) {
	if spec.Environment.Timeout <= 0 {
		return Failed, errors.New("timeout must be positive")
	}
	if ctx.Err() != nil {
		return Cancelled, ctx.Err()
	}
	grace := spec.KillGrace
	if grace <= 0 {
		grace = DefaultKillGrace
	}

	// No CommandContext: on cancellation the whole group must be signalled,
	// not only the direct child.
	cmd := exec.Command(Binary, spec.Args()...)
	cmd.Dir = spec.RepoDir
	cmd.Env = append(os.Environ(), spec.Env...)
	cmd.Stdin = nil // /dev/null
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	pr, pw, err := os.Pipe()
	if err != nil {
		return Failed, fmt.Errorf("create pipe: %w", err)
	}
	cmd.Stdout = pw
	cmd.Stderr = pw
	if err := cmd.Start(); err != nil {
		pr.Close()
		pw.Close()
		return Failed, fmt.Errorf("start %s: %w", Binary, err)
	}
	pw.Close() // the child holds its own copy
	pgid := cmd.Process.Pid

	readDone := make(chan struct{})
	go func() {
		defer close(readDone)
		readLines(pr, logf)
	}()

	timeout := time.NewTimer(spec.Environment.Timeout)
	defer timeout.Stop()
	waitDone := make(chan error, 1)
	go func() { waitDone <- cmd.Wait() }()

	var (
		waitErr  error
		outcome  = Success
		stopped  bool
		killTime <-chan time.Time
	)
	stop := func(o Result) {
		if stopped {
			return
		}
		stopped = true
		outcome = o
		_ = syscall.Kill(-pgid, syscall.SIGTERM)
		killTime = time.After(grace)
	}
loop:
	for {
		select {
		case waitErr = <-waitDone:
			break loop
		case <-ctx.Done():
			stop(Cancelled)
		case <-timeout.C:
			stop(Failed)
		case <-killTime:
			_ = syscall.Kill(-pgid, syscall.SIGKILL)
		}
	}
	// The group leader is gone; make sure nothing it started survives
	// after a timeout or cancel, and that the pipe gets closed.
	if stopped {
		_ = syscall.Kill(-pgid, syscall.SIGKILL)
	}
	select {
	case <-readDone:
	case <-time.After(drainTimeout):
		logf(fmt.Sprintf("[helios-agent] output still open %v after %s exited; stopped reading", drainTimeout, Binary))
	}
	pr.Close()
	<-readDone

	switch {
	case stopped && outcome == Cancelled:
		return Cancelled, errors.New("cancelled")
	case stopped:
		return Failed, fmt.Errorf("timeout after %v", spec.Environment.Timeout)
	case waitErr != nil:
		return Failed, fmt.Errorf("%s: %w", Binary, waitErr)
	}
	return Success, nil
}

// readLines splits r into lines, cutting lines longer than MaxLineBytes.
func readLines(r io.Reader, logf func(string)) {
	br := bufio.NewReaderSize(r, 64*1024)
	var line []byte
	truncated := false
	emit := func() {
		s := line
		if n := len(s); n > 0 && s[n-1] == '\r' {
			s = s[:n-1]
		}
		out := stripControl(string(s))
		if truncated {
			out += truncatedSuffix
		}
		logf(out)
		line = line[:0]
		truncated = false
	}
	for {
		chunk, err := br.ReadSlice('\n')
		data := chunk
		hasNewline := len(data) > 0 && data[len(data)-1] == '\n'
		if hasNewline {
			data = data[:len(data)-1]
		}
		if !truncated {
			room := MaxLineBytes - len(line)
			if len(data) > room {
				line = append(line, data[:cutPoint(data, room)]...)
				truncated = true
			} else {
				line = append(line, data...)
			}
		}
		if hasNewline {
			emit()
		}
		if err == bufio.ErrBufferFull {
			continue
		}
		if err != nil {
			if len(line) > 0 || truncated {
				emit()
			}
			return
		}
	}
}

// stripControl removes ASCII control characters except tab. Helios cannot
// store NUL, and the others (escape sequences, carriage returns, bells)
// only garble the log.
func stripControl(s string) string {
	if strings.IndexFunc(s, isStrippedControl) < 0 {
		return s
	}
	return strings.Map(func(r rune) rune {
		if isStrippedControl(r) {
			return -1
		}
		return r
	}, s)
}

func isStrippedControl(r rune) bool {
	return (r < 0x20 && r != '\t') || r == 0x7f
}

// cutPoint returns the largest n <= limit such that b[:n] does not end inside
// a UTF-8 sequence.
func cutPoint(b []byte, limit int) int {
	if limit <= 0 {
		return 0
	}
	n := limit
	for n > 0 && n > limit-utf8.UTFMax && !utf8.RuneStart(b[n]) {
		n--
	}
	return n
}
