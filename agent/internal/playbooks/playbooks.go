// Package playbooks brings the local clone of the deployment repository up to
// date before each job.
//
// git runs without a shell, with the clone as working directory and with
// terminal prompts disabled. The credential for origin (a read-only deploy
// key) is set up by the operator; the agent never handles it.
package playbooks

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"regexp"
	"strings"
	"time"
)

// Timeout bounds one Update, so an unreachable origin cannot block the agent.
const Timeout = 5 * time.Minute

// maxOutput bounds how much git output is quoted in an error.
const maxOutput = 512

var (
	branchPattern   = regexp.MustCompile(`^[A-Za-z0-9._/-]+$`)
	revisionPattern = regexp.MustCompile(`^([0-9a-f]{40}|[0-9a-f]{64})$`)
)

// Update fetches origin, checks out origin/<branch> detached (discarding local
// changes) and returns the checked-out commit.
func Update(ctx context.Context, dir, branch string) (revision string, err error) {
	if !branchPattern.MatchString(branch) {
		return "", fmt.Errorf("invalid branch %q: must match %s", branch, branchPattern)
	}
	ctx, cancel := context.WithTimeout(ctx, Timeout)
	defer cancel()

	if _, err := run(ctx, dir, "fetch", "--prune", "origin"); err != nil {
		return "", err
	}
	if _, err := run(ctx, dir, "checkout", "--force", "--detach", "origin/"+branch); err != nil {
		return "", err
	}
	out, err := run(ctx, dir, "rev-parse", "HEAD")
	if err != nil {
		return "", err
	}
	rev := strings.TrimSpace(out)
	if !revisionPattern.MatchString(rev) {
		return "", fmt.Errorf("git rev-parse HEAD returned %q, not a commit id", truncate(rev))
	}
	return rev, nil
}

func run(ctx context.Context, dir string, args ...string) (string, error) {
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = dir
	cmd.Env = append(os.Environ(), "GIT_TERMINAL_PROMPT=0")
	cmd.Stdin = nil // /dev/null
	// If a helper (for example ssh) outlives a killed git and keeps the
	// output open, do not wait for it forever.
	cmd.WaitDelay = 5 * time.Second
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	err := cmd.Run()
	if err != nil {
		name := "git " + strings.Join(args, " ")
		if ctxErr := ctx.Err(); ctxErr != nil {
			if errors.Is(ctxErr, context.DeadlineExceeded) {
				return "", fmt.Errorf("%s: no result within %v", name, Timeout)
			}
			return "", fmt.Errorf("%s: %w", name, ctxErr)
		}
		if msg := strings.TrimSpace(stderr.String() + " " + stdout.String()); msg != "" {
			return "", fmt.Errorf("%s: %v: %s", name, err, truncate(msg))
		}
		return "", fmt.Errorf("%s: %w", name, err)
	}
	return stdout.String(), nil
}

func truncate(s string) string {
	s = strings.Join(strings.Fields(s), " ")
	if len(s) > maxOutput {
		return s[:maxOutput] + "..."
	}
	return s
}
