package playbooks

import (
	"context"
	"encoding/base64"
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

// newOrigin creates a bare repository with one commit on branch "main",
// points remoteURL at it and returns it with a working copy that pushes to it.
func newOrigin(t *testing.T) (bare, work string) {
	t.Helper()
	isolateGit(t)
	base := t.TempDir()
	bare = filepath.Join(base, "origin.git")
	work = filepath.Join(base, "work")
	git(t, base, "init", "-q", "--bare", "-b", "main", bare)
	git(t, base, "clone", "-q", bare, work)
	git(t, work, "symbolic-ref", "HEAD", "refs/heads/main")
	commitFile(t, work, "site.yml", "- hosts: all\n")
	git(t, work, "push", "-q", "origin", "main")
	setRemote(t, bare)
	return bare, work
}

func setRemote(t *testing.T, url string) {
	t.Helper()
	old := remoteURL
	remoteURL = func(string) string { return url }
	t.Cleanup(func() { remoteURL = old })
}

func TestRemoteURL_isGitHub(t *testing.T) {
	if got := remoteURL("ls1intum/artemis-ansible"); got != "https://github.com/ls1intum/artemis-ansible.git" {
		t.Fatalf("remoteURL = %q", got)
	}
}

func TestSync_clonesThenFetches(t *testing.T) {
	_, work := newOrigin(t)
	base := filepath.Join(t.TempDir(), "repositories") // created by Sync
	want := git(t, work, "rev-parse", "HEAD")

	dir, rev, err := Sync(context.Background(), base, "ls1intum/artemis-ansible", "main", "")
	if err != nil {
		t.Fatalf("Sync (clone): %v", err)
	}
	if wantDir := filepath.Join(base, "ls1intum", "artemis-ansible"); dir != wantDir {
		t.Fatalf("dir = %q, want %q", dir, wantDir)
	}
	if rev != want {
		t.Fatalf("revision = %q, want %q", rev, want)
	}
	for _, d := range []string{base, filepath.Join(base, "ls1intum")} {
		if fi, err := os.Stat(d); err != nil || fi.Mode().Perm() != 0o750 {
			t.Fatalf("%s: mode %v, err %v; want 0750", d, fi.Mode().Perm(), err)
		}
	}

	// A new commit is fetched and a local modification is discarded.
	want = commitFile(t, work, "site.yml", "- hosts: all\n  tasks: []\n")
	git(t, work, "push", "-q", "origin", "main")
	if err := os.WriteFile(filepath.Join(dir, "site.yml"), []byte("tampered\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	dir2, rev, err := Sync(context.Background(), base, "ls1intum/artemis-ansible", "main", "")
	if err != nil {
		t.Fatalf("Sync (fetch): %v", err)
	}
	if dir2 != dir || rev != want {
		t.Fatalf("second Sync = %q %q, want %q %q", dir2, rev, dir, want)
	}
	content, err := os.ReadFile(filepath.Join(dir, "site.yml"))
	if err != nil || !strings.Contains(string(content), "tasks") {
		t.Fatalf("working tree not updated: %q %v", content, err)
	}
}

func TestSync_branchWithSlash(t *testing.T) {
	_, work := newOrigin(t)
	base := t.TempDir()
	if _, _, err := Sync(context.Background(), base, "o/r", "main", ""); err != nil {
		t.Fatalf("Sync main: %v", err)
	}
	git(t, work, "checkout", "-q", "-b", "feature/helios-runner-wrappers")
	want := commitFile(t, work, "wrapper.yml", "x\n")
	git(t, work, "push", "-q", "origin", "feature/helios-runner-wrappers")

	dir, rev, err := Sync(context.Background(), base, "o/r", "feature/helios-runner-wrappers", "")
	if err != nil {
		t.Fatalf("Sync feature/helios-runner-wrappers: %v", err)
	}
	if rev != want {
		t.Fatalf("revision = %q, want %q", rev, want)
	}
	if _, err := os.Stat(filepath.Join(dir, "wrapper.yml")); err != nil {
		t.Fatalf("branch not checked out: %v", err)
	}
}

func TestSync_tokenOnlyInEnvironment(t *testing.T) {
	const token = "ghs_secretTokenValue123"
	tmp := t.TempDir()
	tokenFile := filepath.Join(tmp, "github-token")
	if err := os.WriteFile(tokenFile, []byte(token+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	// A fake git that records its arguments and environment.
	bin := filepath.Join(tmp, "bin")
	record := filepath.Join(tmp, "record")
	if err := os.Mkdir(bin, 0o755); err != nil {
		t.Fatal(err)
	}
	script := `#!/bin/sh
printf 'argv: %s\n' "$*" >> "$FAKE_GIT_RECORD"
env | sed 's/^/env: /' >> "$FAKE_GIT_RECORD"
case "$1" in
clone) for last; do :; done; mkdir -p "$last/.git" ;;
rev-parse) echo 0123456789abcdef0123456789abcdef01234567 ;;
esac
`
	if err := os.WriteFile(filepath.Join(bin, "git"), []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", bin+string(os.PathListSeparator)+os.Getenv("PATH"))
	t.Setenv("FAKE_GIT_RECORD", record)
	base := filepath.Join(tmp, "repositories")

	for i := 0; i < 2; i++ { // clone, then fetch
		if _, _, err := Sync(context.Background(), base, "o/private", "main", tokenFile); err != nil {
			t.Fatalf("Sync %d: %v", i, err)
		}
	}
	raw, err := os.ReadFile(record)
	if err != nil {
		t.Fatal(err)
	}
	header := "Authorization: Basic " + base64.StdEncoding.EncodeToString([]byte("x-access-token:"+token))
	var argv, sawClone, sawFetch int
	for _, line := range strings.Split(string(raw), "\n") {
		if strings.HasPrefix(line, "argv: ") {
			argv++
			if strings.Contains(line, token) || strings.Contains(line, base64.StdEncoding.EncodeToString([]byte("x-access-token:"+token))) {
				t.Fatalf("token in argv: %q", line)
			}
			if strings.HasPrefix(line, "argv: clone ") {
				sawClone++
				if !strings.Contains(line, "https://github.com/o/private.git") {
					t.Fatalf("clone URL: %q", line)
				}
			}
			if strings.HasPrefix(line, "argv: fetch ") {
				sawFetch++
			}
		}
	}
	if sawClone != 1 || sawFetch != 1 {
		t.Fatalf("clone %d, fetch %d times, want once each:\n%s", sawClone, sawFetch, raw)
	}
	for _, want := range []string{"env: GIT_CONFIG_COUNT=1", "env: GIT_CONFIG_KEY_0=http.https://github.com/.extraHeader", "env: GIT_CONFIG_VALUE_0=" + header} {
		if n := strings.Count(string(raw), want+"\n"); n != argv {
			t.Fatalf("%q in the environment of %d of %d git calls", want, n, argv)
		}
	}
}

func TestSync_unreadableTokenFileIsError(t *testing.T) {
	newOrigin(t)
	_, _, err := Sync(context.Background(), t.TempDir(), "o/r", "main", filepath.Join(t.TempDir(), "missing"))
	if err == nil || !strings.Contains(err.Error(), "token") {
		t.Fatalf("expected a token file error, got %v", err)
	}
}

func TestSync_rejectsInvalidRepositoryOrBranch(t *testing.T) {
	isolateGit(t)
	base := t.TempDir()
	// No git and no shell may run: on a missing PATH any attempt would fail
	// with "executable not found" instead of the validation error.
	t.Setenv("PATH", "")
	for _, repo := range []string{"", "a", "a/b/c", "../..", "a/..", "https://github.com/a/b", "a/b; id"} {
		_, _, err := Sync(context.Background(), base, repo, "main", "")
		if err == nil || !strings.Contains(err.Error(), "repository") {
			t.Fatalf("repository %q: expected a repository validation error, got %v", repo, err)
		}
	}
	for _, branch := range []string{"main; touch x", "", "$(touch x)", "main\nfoo", "a b", "`id`", "-x", "/x", "a..b"} {
		_, _, err := Sync(context.Background(), base, "o/r", branch, "")
		if err == nil || !strings.Contains(err.Error(), "branch") {
			t.Fatalf("branch %q: expected a branch validation error, got %v", branch, err)
		}
	}
	if entries, _ := os.ReadDir(base); len(entries) != 0 {
		t.Fatalf("something was created in the repositories directory: %v", entries)
	}
}

func TestSync_unreachableOriginIsError(t *testing.T) {
	isolateGit(t)
	setRemote(t, filepath.Join(t.TempDir(), "does-not-exist"))
	base := t.TempDir()
	if _, rev, err := Sync(context.Background(), base, "o/r", "main", ""); err == nil {
		t.Fatalf("expected an error for an unreachable origin, got revision %q", rev)
	}
	if _, err := os.Stat(filepath.Join(base, "o", "r")); err == nil {
		t.Fatal("a failed clone left its directory behind")
	}
}

func TestSync_fetchFailureIsError(t *testing.T) {
	newOrigin(t)
	base := t.TempDir()
	if _, _, err := Sync(context.Background(), base, "o/r", "main", ""); err != nil {
		t.Fatal(err)
	}
	setRemote(t, filepath.Join(t.TempDir(), "gone"))
	dir := filepath.Join(base, "o", "r")
	git(t, dir, "remote", "set-url", "origin", filepath.Join(t.TempDir(), "gone"))
	if _, _, err := Sync(context.Background(), base, "o/r", "main", ""); err == nil {
		t.Fatal("expected an error when fetching fails")
	}
}

func TestSync_unknownBranchIsError(t *testing.T) {
	newOrigin(t)
	if _, _, err := Sync(context.Background(), t.TempDir(), "o/r", "no-such-branch", ""); err == nil {
		t.Fatal("expected an error for a branch that does not exist in origin")
	}
}

func TestSync_existingDirectoryThatIsNotACloneIsError(t *testing.T) {
	newOrigin(t)
	base := t.TempDir()
	if err := os.MkdirAll(filepath.Join(base, "o", "r"), 0o750); err != nil {
		t.Fatal(err)
	}
	if _, _, err := Sync(context.Background(), base, "o/r", "main", ""); err == nil {
		t.Fatal("expected an error for a directory that is not a clone")
	}
}

func TestSync_cancelledContextIsError(t *testing.T) {
	newOrigin(t)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, _, err := Sync(ctx, t.TempDir(), "o/r", "main", ""); err == nil {
		t.Fatal("expected an error for a cancelled context")
	}
}

func TestResolvePlaybook_returnsAbsolutePath(t *testing.T) {
	dir := t.TempDir()
	if err := os.MkdirAll(filepath.Join(dir, "playbooks"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "playbooks", "deploy.yml"), []byte("x\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	got, err := ResolvePlaybook(dir, "playbooks/deploy.yml")
	if err != nil {
		t.Fatalf("ResolvePlaybook: %v", err)
	}
	real, _ := filepath.EvalSymlinks(filepath.Join(dir, "playbooks", "deploy.yml"))
	if got != real || !filepath.IsAbs(got) {
		t.Fatalf("ResolvePlaybook = %q, want %q", got, real)
	}
}

func TestResolvePlaybook_followsSymlinkInsideClone(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "real.yml"), []byte("x\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("real.yml", filepath.Join(dir, "link.yml")); err != nil {
		t.Fatal(err)
	}
	got, err := ResolvePlaybook(dir, "link.yml")
	if err != nil || filepath.Base(got) != "real.yml" {
		t.Fatalf("ResolvePlaybook = %q, %v", got, err)
	}
}

func TestResolvePlaybook_rejectsSymlinkEscape(t *testing.T) {
	outside := filepath.Join(t.TempDir(), "evil.yml")
	if err := os.WriteFile(outside, []byte("x\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	if err := os.Symlink(outside, filepath.Join(dir, "deploy.yml")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Dir(outside), filepath.Join(dir, "linked")); err != nil {
		t.Fatal(err)
	}
	for _, p := range []string{"deploy.yml", "linked/evil.yml"} {
		if got, err := ResolvePlaybook(dir, p); err == nil || !strings.Contains(err.Error(), "outside") {
			t.Fatalf("%s: expected an error about leaving the clone, got %q %v", p, got, err)
		}
	}
}

func TestResolvePlaybook_rejectsMissing(t *testing.T) {
	dir := t.TempDir()
	if err := os.Mkdir(filepath.Join(dir, "dir.yml"), 0o755); err != nil {
		t.Fatal(err)
	}
	for _, p := range []string{"missing.yml", "dir.yml"} {
		if _, err := ResolvePlaybook(dir, p); err == nil {
			t.Fatalf("%s: expected an error", p)
		}
	}
}

func TestResolvePlaybook_rejectsInvalidPath(t *testing.T) {
	dir := t.TempDir()
	for _, p := range []string{"../x.yml", "/etc/x.yml", "x.txt"} {
		if _, err := ResolvePlaybook(dir, p); err == nil {
			t.Fatalf("%s: expected an error", p)
		}
	}
}
