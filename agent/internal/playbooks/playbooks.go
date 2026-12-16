// Package playbooks fetches the repository named by a job and locates its
// playbook.
//
// Each repository is cloned once into <baseDir>/<owner>/<name> and fetched
// before every job. git runs without a shell and with terminal prompts
// disabled. A GitHub token for private repositories is read per call and
// given to git only through environment variables, never in argv, URLs or
// error messages.
package playbooks

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"helios-agent/internal/config"
)

// Timeout bounds one Sync, so an unreachable origin cannot block the agent.
const Timeout = 5 * time.Minute

// maxOutput bounds how much git output is quoted in an error.
const maxOutput = 512

var revisionPattern = regexp.MustCompile(`^([0-9a-f]{40}|[0-9a-f]{64})$`)

// remoteURL returns the clone URL of an "owner/name" repository. Tests point
// it at a local repository.
var remoteURL = func(repository string) string { return "https://github.com/" + repository + ".git" }

// Sync clones repository into <baseDir>/<owner>/<name> if it is not there
// yet, otherwise fetches origin, then checks out origin/<branch> detached
// (discarding local changes). It returns the clone directory and the
// checked-out commit. tokenFile, if not empty, holds a GitHub token with read
// access to the repository.
func Sync(ctx context.Context, baseDir, repository, branch, tokenFile string) (dir, revision string, err error) {
	if !config.ValidRepository(repository) {
		return "", "", fmt.Errorf("invalid repository %q: must be \"owner/name\"", repository)
	}
	if !config.ValidBranch(branch) {
		return "", "", fmt.Errorf("invalid branch %q", branch)
	}
	env := []string{"GIT_TERMINAL_PROMPT=0"}
	if tokenFile != "" {
		header, err := authHeader(tokenFile)
		if err != nil {
			return "", "", err
		}
		// Scoped to github.com, so the token never goes to another host (a redirect, a submodule).
		env = append(env, "GIT_CONFIG_COUNT=1", "GIT_CONFIG_KEY_0=http.https://github.com/.extraHeader", "GIT_CONFIG_VALUE_0="+header)
	}
	ctx, cancel := context.WithTimeout(ctx, Timeout)
	defer cancel()

	owner, name, _ := strings.Cut(repository, "/")
	parent := filepath.Join(baseDir, owner)
	dir = filepath.Join(parent, name)
	switch _, err := os.Stat(filepath.Join(dir, ".git")); {
	case errors.Is(err, fs.ErrNotExist):
		if _, err := os.Stat(dir); err == nil {
			return "", "", fmt.Errorf("%s exists but is not a git clone; remove it", dir)
		}
		if err := os.MkdirAll(parent, 0o750); err != nil {
			return "", "", fmt.Errorf("create %s: %w", parent, err)
		}
		if _, err := run(ctx, parent, env, "clone", "--quiet", "--", remoteURL(repository), dir); err != nil {
			return "", "", err
		}
	case err != nil:
		return "", "", fmt.Errorf("check clone %s: %w", dir, err)
	default:
		if _, err := run(ctx, dir, env, "fetch", "--prune", "origin"); err != nil {
			return "", "", err
		}
	}
	if _, err := run(ctx, dir, env, "checkout", "--force", "--detach", "origin/"+branch); err != nil {
		return "", "", err
	}
	out, err := run(ctx, dir, env, "rev-parse", "HEAD")
	if err != nil {
		return "", "", err
	}
	rev := strings.TrimSpace(out)
	if !revisionPattern.MatchString(rev) {
		return "", "", fmt.Errorf("git rev-parse HEAD returned %q, not a commit id", truncate(rev))
	}
	return dir, rev, nil
}

// authHeader reads the token and returns the HTTP header git sends with it.
func authHeader(tokenFile string) (string, error) {
	raw, err := os.ReadFile(tokenFile)
	if err != nil {
		return "", fmt.Errorf("read GitHub token file: %w", err)
	}
	token := strings.TrimSpace(string(raw))
	if token == "" {
		return "", fmt.Errorf("GitHub token file %s is empty", tokenFile)
	}
	return "Authorization: Basic " + base64.StdEncoding.EncodeToString([]byte("x-access-token:"+token)), nil
}

// ResolvePlaybook returns the absolute path of the playbook path inside the
// clone dir, with symlinks resolved. It fails when the playbook is missing,
// not a regular file or resolves outside the clone.
func ResolvePlaybook(dir, path string) (string, error) {
	if !config.ValidPlaybookPath(path) {
		return "", fmt.Errorf("invalid playbook path %q", path)
	}
	root, err := filepath.EvalSymlinks(dir)
	if err != nil {
		return "", fmt.Errorf("resolve clone %s: %w", dir, err)
	}
	resolved, err := filepath.EvalSymlinks(filepath.Join(root, path))
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			return "", fmt.Errorf("playbook %s does not exist in the repository", path)
		}
		return "", fmt.Errorf("resolve playbook %s: %w", path, err)
	}
	if rel, err := filepath.Rel(root, resolved); err != nil || !filepath.IsLocal(rel) {
		return "", fmt.Errorf("playbook %s resolves outside the repository", path)
	}
	fi, err := os.Stat(resolved)
	if err != nil {
		return "", fmt.Errorf("playbook %s: %w", path, err)
	}
	if !fi.Mode().IsRegular() {
		return "", fmt.Errorf("playbook %s is not a regular file", path)
	}
	return resolved, nil
}

func run(ctx context.Context, dir string, env []string, args ...string) (string, error) {
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = dir
	cmd.Env = append(os.Environ(), env...)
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
