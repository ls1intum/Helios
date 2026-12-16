package loop

import (
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"helios-agent/internal/api"
	"helios-agent/internal/config"
)

// This test replaces the interop check with a real Vault and Ansible (neither
// is available in CI): real git with a temporary origin and an existing clone
// in the repositories directory (so playbooks.Sync fetches from the local
// origin instead of cloning from GitHub), the real runner, an httptest Vault and a fake ansible-playbook that records argv,
// working directory and VAULT_TOKEN into files (not into its output).

type integrationSetup struct {
	cfg      config.Config
	origin   string
	clone    string
	record   string
	vault    *fakeVault
	agentLog *syncBuffer
}

func runGit(t *testing.T, dir string, args ...string) string {
	t.Helper()
	cmd := exec.Command("git", args...)
	cmd.Dir = dir
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("git %v: %v\n%s", args, err, out)
	}
	return strings.TrimSpace(string(out))
}

func setupIntegration(t *testing.T, playbookBody string, timeout time.Duration) *integrationSetup {
	t.Helper()
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("git not installed")
	}
	t.Setenv("GIT_CONFIG_GLOBAL", os.DevNull)
	t.Setenv("GIT_CONFIG_NOSYSTEM", "1")
	t.Setenv("GIT_AUTHOR_NAME", "Test")
	t.Setenv("GIT_AUTHOR_EMAIL", "test@example.invalid")
	t.Setenv("GIT_COMMITTER_NAME", "Test")
	t.Setenv("GIT_COMMITTER_EMAIL", "test@example.invalid")

	base, err := filepath.EvalSymlinks(t.TempDir()) // macOS /var -> /private/var, so pwd matches
	if err != nil {
		t.Fatal(err)
	}
	s := &integrationSetup{
		origin:   filepath.Join(base, "origin"),
		clone:    filepath.Join(base, "repositories", "ls1intum", "artemis-ansible"),
		record:   filepath.Join(base, "record"),
		agentLog: &syncBuffer{},
	}
	for _, d := range []string{s.origin, s.record} {
		if err := os.Mkdir(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	runGit(t, s.origin, "init", "-q", "-b", "main")
	for name, content := range map[string]string{"site.yml": "- hosts: all\n", "hosts": "[group_a]\nlocalhost\n"} {
		if err := os.WriteFile(filepath.Join(s.origin, name), []byte(content), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	runGit(t, s.origin, "add", ".")
	runGit(t, s.origin, "commit", "-q", "-m", "initial")
	if err := os.MkdirAll(filepath.Dir(s.clone), 0o750); err != nil {
		t.Fatal(err)
	}
	runGit(t, base, "clone", "-q", s.origin, s.clone)
	// A commit after the clone: the job must run with it.
	if err := os.WriteFile(filepath.Join(s.origin, "site.yml"), []byte("- hosts: all\n  tasks: []\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	runGit(t, s.origin, "commit", "-q", "-am", "update playbook")

	bin := filepath.Join(base, "bin")
	if err := os.Mkdir(bin, 0o755); err != nil {
		t.Fatal(err)
	}
	script := "#!/bin/sh\n" +
		"pwd > \"" + s.record + "/cwd\"\n" +
		"printf '%s\\n' \"$@\" > \"" + s.record + "/args\"\n" +
		"printf '%s' \"$VAULT_TOKEN\" > \"" + s.record + "/token\"\n" +
		"printf '%s' \"$VAULT_ADDR\" > \"" + s.record + "/addr\"\n" +
		"echo 'PLAY [all] ***'\n" + playbookBody
	if err := os.WriteFile(filepath.Join(bin, "ansible-playbook"), []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", bin+string(os.PathListSeparator)+os.Getenv("PATH"))

	s.vault = newFakeVault(t)
	cfg := testConfig(t)
	cfg.RepositoriesDir = filepath.Join(base, "repositories")
	cfg.Environments = map[string]config.EnvConfig{
		"env-a": {Repository: "ls1intum/artemis-ansible", Inventory: "hosts", InventoryGroup: "group_a", Timeout: timeout},
	}
	s.cfg = withVault(t, cfg, s.vault)
	return s
}

// job returns a job for env-a with the integration repository's playbook;
// the repository's case differs from the config on purpose.
func (s *integrationSetup) job(id int64) api.Job {
	return api.Job{
		JobID: id, EnvironmentName: "env-a", CommitSha: goodSha,
		PlaybookRepository: "LS1Intum/Artemis-Ansible", PlaybookBranch: "main", PlaybookPath: "site.yml",
	}
}

func (s *integrationSetup) options() Options {
	opts := fastOptions(nil) // the real runner
	opts.SyncRepo = nil      // the real repository fetch
	opts.Logger = log.New(s.agentLog, "", 0)
	return opts
}

func (s *integrationSetup) read(t *testing.T, name string) string {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(s.record, name))
	if err != nil {
		t.Fatalf("fake ansible-playbook did not record %s: %v", name, err)
	}
	return string(b)
}

// check asserts the parts common to every outcome.
func (s *integrationSetup) check(t *testing.T, f *fakeHelios, jobID int64) {
	t.Helper()
	revoked := waitRevoked(t, s.vault, 1)
	_, issued, _ := s.vault.snapshot()
	if len(issued) != 1 || len(revoked) != 1 || revoked[0] != issued[0] {
		t.Fatalf("issued %q, revoked %q: want the job's token revoked once", issued, revoked)
	}
	token := issued[0]

	lines := f.allLogLines(jobID)
	want := runGit(t, s.origin, "rev-parse", "HEAD")
	if !containsLine(lines, "playbook repository ls1intum/artemis-ansible at "+want+" (branch main)") {
		t.Fatalf("log does not name the new origin revision %s: %q", want, lines)
	}
	if got := runGit(t, s.clone, "rev-parse", "HEAD"); got != want {
		t.Fatalf("clone HEAD = %s, want %s", got, want)
	}

	if got := s.read(t, "token"); got != token {
		t.Fatalf("VAULT_TOKEN in the playbook's environment = %q, want %q", got, token)
	}
	if got := s.read(t, "addr"); got != s.vault.srv.URL {
		t.Fatalf("VAULT_ADDR = %q, want %q", got, s.vault.srv.URL)
	}
	if got := strings.TrimSpace(s.read(t, "cwd")); got != s.clone {
		t.Fatalf("working directory = %q, want the clone %q", got, s.clone)
	}
	args := s.read(t, "args")
	wantArgs := strings.Join([]string{
		filepath.Join(s.clone, "site.yml"), "-i", filepath.Join(s.clone, "hosts"), "--limit", "group_a",
		"-e", "artifact_ref=" + goodSha, "-e", "environment=env-a",
	}, "\n") + "\n"
	if args != wantArgs {
		t.Fatalf("argv:\n%s\nwant:\n%s", args, wantArgs)
	}
	if strings.Contains(args, token) {
		t.Fatal("token on the command line")
	}
	if strings.Contains(strings.Join(lines, "\n"), token) || strings.Contains(s.agentLog.String(), token) {
		t.Fatal("token in the job log or the agent log")
	}
	if !containsLine(lines, "PLAY [all]") {
		t.Fatalf("playbook output missing from the log: %q", lines)
	}
}

func TestIntegration_gitVaultAnsible_success(t *testing.T) {
	s := setupIntegration(t, "exit 0\n", time.Minute)
	f := newFakeHelios(t, s.job(21))
	start(t, s.cfg, f, s.options())
	waitFor(t, "SUCCESS", hasStatus(f, "21:DEPLOYMENT_SUCCESS"))
	s.check(t, f, 21)
}

func TestIntegration_gitVaultAnsible_cancel(t *testing.T) {
	s := setupIntegration(t, "sleep 30\n", time.Minute)
	f := newFakeHelios(t, s.job(22))
	opts := s.options()
	// A cancel reaches the agent only in a log or heartbeat response; the quiet
	// playbook may have flushed all its output before the flag is set.
	opts.HeartbeatInterval = 20 * time.Millisecond
	start(t, s.cfg, f, opts)
	waitFor(t, "the playbook to start", func() bool {
		_, err := os.Stat(filepath.Join(s.record, "addr"))
		return err == nil
	})
	f.cancelRequested.Store(true)
	waitFor(t, "CANCELLED", hasStatus(f, "22:CANCELLED"))
	s.check(t, f, 22)
}

func TestIntegration_gitVaultAnsible_timeout(t *testing.T) {
	s := setupIntegration(t, "sleep 30\n", 500*time.Millisecond)
	f := newFakeHelios(t, s.job(23))
	start(t, s.cfg, f, s.options())
	waitFor(t, "FAILED", hasStatus(f, "23:FAILED"))
	s.check(t, f, 23)
	if !containsLine(f.allLogLines(23), "timeout") {
		t.Fatalf("expected the timeout in the log, got %q", f.allLogLines(23))
	}
}

func TestIntegration_repositoryFetchFails_nothingRuns(t *testing.T) {
	s := setupIntegration(t, "exit 0\n", time.Minute)
	runGit(t, s.clone, "remote", "set-url", "origin", filepath.Join(t.TempDir(), "gone"))
	f := newFakeHelios(t, s.job(24))
	start(t, s.cfg, f, s.options())
	waitFor(t, "FAILED", hasStatus(f, "24:FAILED"))
	if _, err := os.Stat(filepath.Join(s.record, "args")); err == nil {
		t.Fatal("ansible-playbook ran although the repository fetch failed")
	}
	if logins, _, _ := s.vault.snapshot(); logins != 0 {
		t.Fatalf("Vault login although the repository fetch failed (%d)", logins)
	}
	if !containsLine(f.allLogLines(24), "fetching the playbook repository failed") {
		t.Fatalf("log does not name the failed step: %q", f.allLogLines(24))
	}
}
