package runner

import (
	"context"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"helios-agent/internal/config"
)

const sha = "0123456789abcdef0123456789abcdef01234567"

// installFake writes a fake ansible-playbook script into a fresh directory and
// puts only that directory (plus the system directories the script needs) on PATH.
func installFake(t *testing.T, script string) {
	t.Helper()
	dir := t.TempDir()
	path := filepath.Join(dir, "ansible-playbook")
	if err := os.WriteFile(path, []byte("#!/bin/sh\n"+script), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir+":/usr/bin:/bin")
}

type collector struct {
	mu    sync.Mutex
	lines []string
}

func (c *collector) logf(line string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.lines = append(c.lines, line)
}

func (c *collector) snapshot() []string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return append([]string(nil), c.lines...)
}

func spec(t *testing.T, timeout time.Duration) RunSpec {
	t.Helper()
	repo := t.TempDir()
	repo, err := filepath.EvalSymlinks(repo) // macOS /var -> /private/var, so pwd matches
	if err != nil {
		t.Fatal(err)
	}
	return RunSpec{
		EnvironmentName: "artemis-test1.artemis.cit.tum.de",
		CommitSha:       sha,
		RepoDir:         repo,
		Playbook:        filepath.Join(repo, "playbooks/deploy.yml"),
		Inventory:       "hosts",
		Environment: config.EnvConfig{
			Repository:     "ls1intum/artemis-ansible",
			Inventory:      "hosts",
			InventoryGroup: "artemistest1",
			Timeout:        timeout,
		},
	}
}

func TestRun_buildsExpectedArgs(t *testing.T) {
	installFake(t, `echo "cwd=$(pwd)"
for a in "$@"; do echo "arg=$a"; done
`)
	s := spec(t, 10*time.Second)
	var c collector
	res, err := Run(context.Background(), s, c.logf)
	if err != nil || res != Success {
		t.Fatalf("res=%v err=%v", res, err)
	}
	want := []string{
		"cwd=" + s.RepoDir,
		"arg=" + filepath.Join(s.RepoDir, "playbooks/deploy.yml"),
		"arg=-i",
		"arg=" + filepath.Join(s.RepoDir, "hosts"),
		"arg=--limit",
		"arg=artemistest1",
		"arg=-e",
		"arg=artifact_ref=" + sha,
		"arg=-e",
		"arg=environment=artemis-test1.artemis.cit.tum.de",
	}
	got := c.snapshot()
	if strings.Join(got, "\n") != strings.Join(want, "\n") {
		t.Fatalf("output:\n%s\nwant:\n%s", strings.Join(got, "\n"), strings.Join(want, "\n"))
	}
	for _, l := range got {
		if strings.HasPrefix(l, "arg=@") || strings.Contains(l, "-e @") {
			t.Fatalf("unexpected secrets file argument %q", l)
		}
	}
}

func TestRun_passesExtraEnv(t *testing.T) {
	installFake(t, `echo "x=$HELIOS_TEST_VAR"`)
	s := spec(t, 10*time.Second)
	s.Env = []string{"HELIOS_TEST_VAR=hello"}
	var c collector
	if res, err := Run(context.Background(), s, c.logf); err != nil || res != Success {
		t.Fatalf("res=%v err=%v", res, err)
	}
	if got := c.snapshot(); len(got) != 1 || got[0] != "x=hello" {
		t.Fatalf("got %q", got)
	}
}

func TestRun_tokenInEnvNotInArgv(t *testing.T) {
	const token = "hvs.secret-token-for-test"
	installFake(t, `for a in "$@"; do echo "arg=$a"; done
echo "token=$VAULT_TOKEN"
echo "addr=$VAULT_ADDR"
`)
	s := spec(t, 10*time.Second)
	s.Env = []string{"VAULT_ADDR=https://vault.example", "VAULT_TOKEN=" + token}
	var c collector
	if res, err := Run(context.Background(), s, c.logf); err != nil || res != Success {
		t.Fatalf("res=%v err=%v", res, err)
	}
	got := c.snapshot()
	sawToken, sawAddr := false, false
	for _, l := range got {
		switch {
		case strings.HasPrefix(l, "arg=") && strings.Contains(l, token):
			t.Fatalf("token on the command line: %q", l)
		case l == "token="+token:
			sawToken = true
		case l == "addr=https://vault.example":
			sawAddr = true
		}
	}
	if !sawToken || !sawAddr {
		t.Fatalf("VAULT_TOKEN/VAULT_ADDR not in the process environment: %q", got)
	}
	for _, a := range s.Args() {
		if strings.Contains(a, token) {
			t.Fatalf("token in Args(): %q", s.Args())
		}
	}
}

func TestRun_streamsOutputLines(t *testing.T) {
	marker := filepath.Join(t.TempDir(), "continue")
	installFake(t, `echo first
echo err-line >&2
while [ ! -f "`+marker+`" ]; do sleep 0.02; done
printf 'last-without-newline'
`)
	s := spec(t, 10*time.Second)
	var c collector
	done := make(chan struct{})
	var res Result
	var err error
	go func() {
		res, err = Run(context.Background(), s, c.logf)
		close(done)
	}()

	// The first two lines must arrive while the process is still running.
	deadline := time.Now().Add(5 * time.Second)
	for len(c.snapshot()) < 2 {
		if time.Now().After(deadline) {
			t.Fatalf("lines not streamed while running, got %q", c.snapshot())
		}
		time.Sleep(10 * time.Millisecond)
	}
	select {
	case <-done:
		t.Fatal("process finished before it was allowed to")
	default:
	}
	if err := os.WriteFile(marker, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	<-done
	if err != nil || res != Success {
		t.Fatalf("res=%v err=%v", res, err)
	}
	got := c.snapshot()
	if len(got) != 3 || got[0] != "first" || got[1] != "err-line" || got[2] != "last-without-newline" {
		t.Fatalf("got %q", got)
	}
}

func TestRun_nonZeroExitIsFailed(t *testing.T) {
	installFake(t, `echo boom; exit 3`)
	var c collector
	res, err := Run(context.Background(), spec(t, 10*time.Second), c.logf)
	if res != Failed || err == nil {
		t.Fatalf("res=%v err=%v", res, err)
	}
}

func TestRun_missingBinaryIsFailed(t *testing.T) {
	t.Setenv("PATH", t.TempDir())
	var c collector
	res, err := Run(context.Background(), spec(t, 10*time.Second), c.logf)
	if res != Failed || err == nil {
		t.Fatalf("res=%v err=%v", res, err)
	}
}

func TestRun_truncatesVeryLongLines(t *testing.T) {
	installFake(t, `head -c 100000 /dev/zero | tr '\0' 'a'; echo; echo after`)
	var c collector
	if res, err := Run(context.Background(), spec(t, 10*time.Second), c.logf); err != nil || res != Success {
		t.Fatalf("res=%v err=%v", res, err)
	}
	got := c.snapshot()
	if len(got) != 2 || got[1] != "after" {
		t.Fatalf("got %d lines, last %q", len(got), got[len(got)-1])
	}
	if len(got[0]) > MaxLineBytes+64 || !strings.HasSuffix(got[0], "[truncated]") {
		t.Fatalf("first line has %d bytes, suffix %q", len(got[0]), got[0][len(got[0])-20:])
	}
}

// startsChild makes the fake start a background grandchild in the same process
// group, writes its pid, and then waits forever.
func startsChild(pidFile string) string {
	return `sleep 300 &
echo $! > "` + pidFile + `"
echo started
wait
`
}

func waitForPid(t *testing.T, pidFile string) int {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for {
		b, err := os.ReadFile(pidFile)
		if err == nil && strings.TrimSpace(string(b)) != "" {
			pid, err := strconv.Atoi(strings.TrimSpace(string(b)))
			if err != nil {
				t.Fatal(err)
			}
			return pid
		}
		if time.Now().After(deadline) {
			t.Fatal("fake did not start its child")
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func assertDead(t *testing.T, pid int) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for {
		if err := syscall.Kill(pid, 0); err == syscall.ESRCH {
			return
		}
		if time.Now().After(deadline) {
			syscall.Kill(pid, syscall.SIGKILL)
			t.Fatalf("grandchild %d still alive: process group was not killed", pid)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func TestRun_timeoutKillsProcessGroup(t *testing.T) {
	pidFile := filepath.Join(t.TempDir(), "child.pid")
	installFake(t, startsChild(pidFile))
	var c collector
	start := time.Now()
	res, err := Run(context.Background(), spec(t, 500*time.Millisecond), c.logf)
	if res != Failed || err == nil || !strings.Contains(err.Error(), "timeout") {
		t.Fatalf("res=%v err=%v", res, err)
	}
	if elapsed := time.Since(start); elapsed > 15*time.Second {
		t.Fatalf("took %v", elapsed)
	}
	assertDead(t, waitForPid(t, pidFile))
}

func TestRun_cancelKillsProcess(t *testing.T) {
	pidFile := filepath.Join(t.TempDir(), "child.pid")
	installFake(t, startsChild(pidFile))
	var c collector
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	var res Result
	var err error
	go func() {
		res, err = Run(ctx, spec(t, time.Minute), c.logf)
		close(done)
	}()
	pid := waitForPid(t, pidFile)
	cancel()
	select {
	case <-done:
	case <-time.After(15 * time.Second):
		t.Fatal("Run did not return after cancel")
	}
	if res != Cancelled {
		t.Fatalf("res=%v err=%v", res, err)
	}
	assertDead(t, pid)
}

func TestRun_sigtermIgnoringProcessIsKilledAfterGrace(t *testing.T) {
	installFake(t, `trap '' TERM
echo started
while true; do sleep 0.05; done
`)
	s := spec(t, 300*time.Millisecond)
	s.KillGrace = 200 * time.Millisecond
	var c collector
	res, _ := Run(context.Background(), s, c.logf)
	if res != Failed {
		t.Fatalf("res=%v", res)
	}
}

func TestRun_stripsControlCharactersButKeepsTabs(t *testing.T) {
	installFake(t, `printf 'a\000b\tc\033[0m\r\n'
printf 'bell\007end\n'
`)
	var c collector
	if res, err := Run(context.Background(), spec(t, 10*time.Second), c.logf); res != Success {
		t.Fatalf("Run = %v, %v", res, err)
	}
	got := c.snapshot()
	want := []string{"ab\tc[0m", "bellend"}
	if len(got) != len(want) || got[0] != want[0] || got[1] != want[1] {
		t.Fatalf("lines = %q, want %q", got, want)
	}
}
