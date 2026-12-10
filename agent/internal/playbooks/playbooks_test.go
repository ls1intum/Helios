package playbooks

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

// isolateGit makes git ignore the developer's global and system config (for
// example commit signing) and gives commits a fixed identity.
func isolateGit(t *testing.T) {
	t.Helper()
	t.Setenv("GIT_CONFIG_GLOBAL", os.DevNull)
	t.Setenv("GIT_CONFIG_NOSYSTEM", "1")
	t.Setenv("GIT_AUTHOR_NAME", "Test")
	t.Setenv("GIT_AUTHOR_EMAIL", "test@example.invalid")
	t.Setenv("GIT_COMMITTER_NAME", "Test")
	t.Setenv("GIT_COMMITTER_EMAIL", "test@example.invalid")
}

func git(t *testing.T, dir string, args ...string) string {
	t.Helper()
	cmd := exec.Command("git", args...)
	cmd.Dir = dir
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("git %v: %v\n%s", args, err, out)
	}
	return strings.TrimSpace(string(out))
}

func commitFile(t *testing.T, repo, name, content string) string {
	t.Helper()
	if err := os.WriteFile(filepath.Join(repo, name), []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
	git(t, repo, "add", name)
	git(t, repo, "commit", "-q", "-m", "change "+name)
	return git(t, repo, "rev-parse", "HEAD")
}

// originAndClone creates an origin repository with one commit on branch
// "main" and a clone of it.
func originAndClone(t *testing.T) (origin, clone string) {
	t.Helper()
	isolateGit(t)
	base := t.TempDir()
	origin = filepath.Join(base, "origin")
	clone = filepath.Join(base, "clone")
	if err := os.Mkdir(origin, 0o755); err != nil {
		t.Fatal(err)
	}
	git(t, origin, "init", "-q", "-b", "main")
	commitFile(t, origin, "site.yml", "- hosts: all\n")
	git(t, base, "clone", "-q", origin, clone)
	return origin, clone
}

func TestUpdate_fetchesAndChecksOutConfiguredBranch(t *testing.T) {
	origin, clone := originAndClone(t)
	want := commitFile(t, origin, "site.yml", "- hosts: all\n  tasks: []\n")

	rev, err := Update(context.Background(), clone, "main")
	if err != nil {
		t.Fatalf("Update: %v", err)
	}
	if rev != want {
		t.Fatalf("revision = %q, want the new origin commit %q", rev, want)
	}
	if got := git(t, clone, "rev-parse", "HEAD"); got != want {
		t.Fatalf("HEAD = %q, want %q", got, want)
	}
	content, err := os.ReadFile(filepath.Join(clone, "site.yml"))
	if err != nil || !strings.Contains(string(content), "tasks") {
		t.Fatalf("working tree not updated: %q %v", content, err)
	}

	// A local modification is discarded and another branch can be selected.
	if err := os.WriteFile(filepath.Join(clone, "site.yml"), []byte("tampered\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	git(t, origin, "checkout", "-q", "-b", "release/1")
	wantRelease := commitFile(t, origin, "release.yml", "x\n")
	rev, err = Update(context.Background(), clone, "release/1")
	if err != nil {
		t.Fatalf("Update release/1: %v", err)
	}
	if rev != wantRelease {
		t.Fatalf("revision = %q, want %q", rev, wantRelease)
	}
	content, _ = os.ReadFile(filepath.Join(clone, "site.yml"))
	if strings.Contains(string(content), "tampered") {
		t.Fatal("local modification survived the checkout")
	}
}

func TestUpdate_failureIsReturned(t *testing.T) {
	_, clone := originAndClone(t)
	git(t, clone, "remote", "set-url", "origin", filepath.Join(t.TempDir(), "does-not-exist"))
	if rev, err := Update(context.Background(), clone, "main"); err == nil {
		t.Fatalf("expected an error for an unreachable origin, got revision %q", rev)
	}
}

func TestUpdate_unknownBranchIsError(t *testing.T) {
	_, clone := originAndClone(t)
	if _, err := Update(context.Background(), clone, "no-such-branch"); err == nil {
		t.Fatal("expected an error for a branch that does not exist in origin")
	}
}

func TestUpdate_notARepositoryIsError(t *testing.T) {
	isolateGit(t)
	if _, err := Update(context.Background(), t.TempDir(), "main"); err == nil {
		t.Fatal("expected an error for a directory that is not a clone")
	}
}

func TestUpdate_rejectsBranchWithMetacharacters(t *testing.T) {
	isolateGit(t)
	dir := t.TempDir()
	marker := filepath.Join(dir, "x")
	// No git and no shell may run: on a missing PATH any attempt would fail
	// with "executable not found" instead of the validation error.
	t.Setenv("PATH", "")
	for _, branch := range []string{"main; touch " + marker, "", "$(touch x)", "main\nfoo", "a b", "`id`"} {
		_, err := Update(context.Background(), dir, branch)
		if err == nil || !strings.Contains(err.Error(), "branch") {
			t.Fatalf("branch %q: expected a branch validation error, got %v", branch, err)
		}
	}
	if _, err := os.Stat(marker); err == nil {
		t.Fatal("something was executed")
	}
}

func TestUpdate_cancelledContextIsError(t *testing.T) {
	_, clone := originAndClone(t)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := Update(ctx, clone, "main"); err == nil {
		t.Fatal("expected an error for a cancelled context")
	}
}
