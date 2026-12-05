package loop

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"helios-agent/internal/api"
	"helios-agent/internal/config"
	"helios-agent/internal/runner"
)

// ---------------------------------------------------------------- fake Vault

type fakeVault struct {
	srv *httptest.Server

	mu      sync.Mutex
	logins  int
	issued  []string
	revoked []string
	down    bool // login answers 503
}

func newFakeVault(t *testing.T) *fakeVault {
	f := &fakeVault{}
	f.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		defer f.mu.Unlock()
		switch r.URL.Path {
		case "/v1/auth/approle/login":
			var body struct {
				RoleID   string `json:"role_id"`
				SecretID string `json:"secret_id"`
			}
			if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.RoleID != "test-role" || body.SecretID != "test-secret" {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			f.logins++
			if f.down {
				w.WriteHeader(http.StatusServiceUnavailable)
				return
			}
			tok := fmt.Sprintf("hvs.loop-test-token-%d", f.logins)
			f.issued = append(f.issued, tok)
			fmt.Fprintf(w, `{"auth":{"client_token":%q}}`, tok)
		case "/v1/auth/token/revoke-self":
			f.revoked = append(f.revoked, r.Header.Get("X-Vault-Token"))
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	t.Cleanup(f.srv.Close)
	return f
}

func (f *fakeVault) snapshot() (logins int, issued, revoked []string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.logins, append([]string(nil), f.issued...), append([]string(nil), f.revoked...)
}

// withVault adds a vault section pointing at f, with credential files.
func withVault(t *testing.T, cfg config.Config, f *fakeVault) config.Config {
	dir := t.TempDir()
	role := filepath.Join(dir, "role-id")
	secret := filepath.Join(dir, "secret-id")
	if err := os.WriteFile(role, []byte("test-role\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(secret, []byte("test-secret\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg.Vault = &config.Vault{Address: f.srv.URL, RoleIDFile: role, SecretIDFile: secret}
	return cfg
}

func envValue(env []string, key string) (string, bool) {
	for _, e := range env {
		if k, v, ok := strings.Cut(e, "="); ok && k == key {
			return v, true
		}
	}
	return "", false
}

func waitRevoked(t *testing.T, v *fakeVault, n int) []string {
	t.Helper()
	waitFor(t, fmt.Sprintf("%d revoke-self call(s)", n), func() bool {
		_, _, revoked := v.snapshot()
		return len(revoked) >= n
	})
	_, _, revoked := v.snapshot()
	return revoked
}

// ---------------------------------------------------------------- tests

func TestLoop_logsDeploymentRepositoryRevision(t *testing.T) {
	var gotDir, gotBranch string
	var mu sync.Mutex
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		return runner.Success, nil
	}
	opts := fastOptions(run)
	opts.UpdateRepo = func(ctx context.Context, dir, branch string) (string, error) {
		mu.Lock()
		defer mu.Unlock()
		gotDir, gotBranch = dir, branch
		return testRevision, nil
	}
	f := newFakeHelios(t, api.Job{JobID: 1, EnvironmentName: "env-a", CommitSha: goodSha})
	start(t, testConfig(t), f, opts)
	waitFor(t, "SUCCESS", hasStatus(f, "1:DEPLOYMENT_SUCCESS"))
	if !containsLine(f.allLogLines(1), "deployment repository at "+testRevision) {
		t.Fatalf("revision not in the job log: %q", f.allLogLines(1))
	}
	mu.Lock()
	defer mu.Unlock()
	if gotDir != "/opt/deploy" || gotBranch != "main" {
		t.Fatalf("Update(%q, %q), want the configured clone and branch", gotDir, gotBranch)
	}
}

func TestLoop_repoUpdateFails_postsFailedWithoutRunning(t *testing.T) {
	v := newFakeVault(t)
	opts := fastOptions(neverRun(t))
	opts.UpdateRepo = func(ctx context.Context, dir, branch string) (string, error) {
		return "", errors.New("git fetch --prune origin: exit status 128: could not read from remote repository")
	}
	f := newFakeHelios(t, api.Job{JobID: 2, EnvironmentName: "env-a", CommitSha: goodSha})
	start(t, withVault(t, testConfig(t), v), f, opts)
	waitFor(t, "FAILED", hasStatus(f, "2:FAILED"))
	lines := f.allLogLines(2)
	if !containsLine(lines, "deployment repository") || !containsLine(lines, "could not read from remote") {
		t.Fatalf("expected a log line naming the repository step and the reason, got %q", lines)
	}
	if logins, _, _ := v.snapshot(); logins != 0 {
		t.Fatalf("Vault login after a failed repository update (%d logins)", logins)
	}
}

func TestLoop_vaultDown_postsFailedWithoutRunning(t *testing.T) {
	v := newFakeVault(t)
	v.down = true
	f := newFakeHelios(t, api.Job{JobID: 3, EnvironmentName: "env-a", CommitSha: goodSha})
	start(t, withVault(t, testConfig(t), v), f, fastOptions(neverRun(t)))
	waitFor(t, "FAILED", hasStatus(f, "3:FAILED"))
	lines := f.allLogLines(3)
	if !containsLine(lines, "Vault login failed") || !containsLine(lines, "503") {
		t.Fatalf("expected a log line naming the Vault step and the reason, got %q", lines)
	}
	if !containsLine(lines, "nothing was executed") {
		t.Fatalf("expected the log to say nothing was executed, got %q", lines)
	}
}

func TestLoop_vaultUnreachable_postsFailedWithoutRunning(t *testing.T) {
	v := newFakeVault(t)
	cfg := withVault(t, testConfig(t), v)
	v.srv.Close()
	f := newFakeHelios(t, api.Job{JobID: 3, EnvironmentName: "env-a", CommitSha: goodSha})
	start(t, cfg, f, fastOptions(neverRun(t)))
	waitFor(t, "FAILED", hasStatus(f, "3:FAILED"))
	if !containsLine(f.allLogLines(3), "Vault login failed") {
		t.Fatalf("expected a log line naming the Vault step, got %q", f.allLogLines(3))
	}
}

func TestLoop_revokesTokenAfterRun(t *testing.T) {
	v := newFakeVault(t)
	var spec runner.RunSpec
	var mu sync.Mutex
	run := func(ctx context.Context, s runner.RunSpec, logf func(string)) (runner.Result, error) {
		mu.Lock()
		spec = s
		mu.Unlock()
		if _, _, revoked := v.snapshot(); len(revoked) != 0 {
			t.Error("token revoked before the run ended")
		}
		return runner.Success, nil
	}
	f := newFakeHelios(t, api.Job{JobID: 4, EnvironmentName: "env-a", CommitSha: goodSha})
	start(t, withVault(t, testConfig(t), v), f, fastOptions(run))
	waitFor(t, "SUCCESS", hasStatus(f, "4:DEPLOYMENT_SUCCESS"))
	revoked := waitRevoked(t, v, 1)
	_, issued, _ := v.snapshot()
	if len(issued) != 1 || len(revoked) != 1 || revoked[0] != issued[0] {
		t.Fatalf("issued %q, revoked %q: want the issued token revoked once", issued, revoked)
	}
	mu.Lock()
	defer mu.Unlock()
	if tok, _ := envValue(spec.Env, "VAULT_TOKEN"); tok != issued[0] {
		t.Fatalf("VAULT_TOKEN = %q, want %q", tok, issued[0])
	}
	if addr, _ := envValue(spec.Env, "VAULT_ADDR"); addr != v.srv.URL {
		t.Fatalf("VAULT_ADDR = %q, want %q", addr, v.srv.URL)
	}
	if len(spec.Env) != 2 {
		t.Fatalf("Env = %d entries, want only VAULT_ADDR and VAULT_TOKEN", len(spec.Env))
	}
}

func TestLoop_revokesTokenAfterFailedRun(t *testing.T) {
	v := newFakeVault(t)
	run := func(ctx context.Context, s runner.RunSpec, logf func(string)) (runner.Result, error) {
		return runner.Failed, errors.New("timeout after 1m0s")
	}
	f := newFakeHelios(t, api.Job{JobID: 4, EnvironmentName: "env-a", CommitSha: goodSha})
	start(t, withVault(t, testConfig(t), v), f, fastOptions(run))
	waitFor(t, "FAILED", hasStatus(f, "4:FAILED"))
	waitRevoked(t, v, 1)
}

func TestLoop_revokesTokenAfterCancel(t *testing.T) {
	v := newFakeVault(t)
	run := func(ctx context.Context, s runner.RunSpec, logf func(string)) (runner.Result, error) {
		<-ctx.Done()
		return runner.Cancelled, ctx.Err()
	}
	f := newFakeHelios(t, api.Job{JobID: 5, EnvironmentName: "env-a", CommitSha: goodSha})
	f.cancelRequested.Store(true)
	start(t, withVault(t, testConfig(t), v), f, fastOptions(run))
	waitFor(t, "CANCELLED", hasStatus(f, "5:CANCELLED"))
	revoked := waitRevoked(t, v, 1)
	if _, issued, _ := v.snapshot(); revoked[0] != issued[0] {
		t.Fatalf("revoked %q, issued %q", revoked, issued)
	}
}

func TestLoop_revokesTokenOnShutdown(t *testing.T) {
	v := newFakeVault(t)
	started := make(chan struct{})
	run := func(ctx context.Context, s runner.RunSpec, logf func(string)) (runner.Result, error) {
		close(started)
		<-ctx.Done()
		return runner.Cancelled, ctx.Err()
	}
	f := newFakeHelios(t, api.Job{JobID: 6, EnvironmentName: "env-a", CommitSha: goodSha})
	stop := start(t, withVault(t, testConfig(t), v), f, fastOptions(run))
	<-started
	stop() // the job's context is cancelled: revoking must use its own context
	if _, _, revoked := v.snapshot(); len(revoked) != 1 {
		t.Fatalf("revoke-self calls after shutdown = %q, want 1", revoked)
	}
	if !hasStatus(f, "6:FAILED")() {
		t.Fatal("job interrupted by shutdown not reported as FAILED")
	}
}

func TestLoop_noVaultSection_runsWithoutToken(t *testing.T) {
	var env []string
	var mu sync.Mutex
	run := func(ctx context.Context, s runner.RunSpec, logf func(string)) (runner.Result, error) {
		mu.Lock()
		env = s.Env
		mu.Unlock()
		return runner.Success, nil
	}
	f := newFakeHelios(t, api.Job{JobID: 7, EnvironmentName: "env-a", CommitSha: goodSha})
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "SUCCESS", hasStatus(f, "7:DEPLOYMENT_SUCCESS"))
	mu.Lock()
	defer mu.Unlock()
	if len(env) != 0 {
		t.Fatalf("Env = %q, want none without a vault section", env)
	}
}

func TestLoop_agentNeverLogsToken(t *testing.T) {
	v := newFakeVault(t)
	run := func(ctx context.Context, s runner.RunSpec, logf func(string)) (runner.Result, error) {
		logf("TASK [deploy]")
		return runner.Success, nil
	}
	var agentLog syncBuffer
	opts := fastOptions(run)
	opts.Logger = log.New(&agentLog, "", 0)
	f := newFakeHelios(t,
		api.Job{JobID: 8, EnvironmentName: "env-a", CommitSha: goodSha},
		api.Job{JobID: 9, EnvironmentName: "env-b", CommitSha: goodSha},
	)
	start(t, withVault(t, testConfig(t), v), f, opts)
	waitFor(t, "both jobs", func() bool {
		return hasStatus(f, "8:DEPLOYMENT_SUCCESS")() && hasStatus(f, "9:DEPLOYMENT_SUCCESS")()
	})
	waitRevoked(t, v, 2)
	_, issued, _ := v.snapshot()
	all := agentLog.String() + strings.Join(f.allLogLines(8), "\n") + strings.Join(f.allLogLines(9), "\n")
	for _, tok := range issued {
		if strings.Contains(all, tok) {
			t.Fatalf("token %q appears in a log", tok)
		}
	}
	for _, secret := range []string{"test-role", "test-secret"} {
		if strings.Contains(all, secret) {
			t.Fatalf("AppRole credential %q appears in a log", secret)
		}
	}
	if !containsLine(f.allLogLines(8), "Vault token") {
		t.Fatalf("expected the job log to mention the Vault token step, got %q", f.allLogLines(8))
	}
}

func TestLoop_shutdown_reportsStatusEvenIfLogFlushHangs(t *testing.T) {
	started := make(chan struct{})
	run := func(ctx context.Context, s runner.RunSpec, logf func(string)) (runner.Result, error) {
		logf("working")
		close(started)
		<-ctx.Done()
		return runner.Cancelled, ctx.Err()
	}
	f := newFakeHelios(t, api.Job{JobID: 10, EnvironmentName: "env-a", CommitSha: goodSha})
	opts := fastOptions(run)
	opts.ShutdownTimeout = 400 * time.Millisecond
	stop := start(t, testConfig(t), f, opts)
	<-started
	f.hangLog.Store(true) // Helios accepts the status but never answers a log request
	begin := time.Now()
	stop()
	if !hasStatus(f, "10:FAILED")() {
		t.Fatal("terminal status starved by the hanging log flush")
	}
	if d := time.Since(begin); d > 2*time.Second {
		t.Fatalf("shutdown took %v, want about the shutdown budget", d)
	}
}

func TestLoop_tokenEchoedByPlaybook_isRedactedInJobLog(t *testing.T) {
	v := newFakeVault(t)
	run := func(ctx context.Context, s runner.RunSpec, logf func(string)) (runner.Result, error) {
		tok, _ := envValue(s.Env, "VAULT_TOKEN")
		logf("debug: VAULT_TOKEN=" + tok + " (again: " + tok + ")")
		return runner.Success, nil
	}
	f := newFakeHelios(t, api.Job{JobID: 15, EnvironmentName: "env-a", CommitSha: goodSha})
	start(t, withVault(t, testConfig(t), v), f, fastOptions(run))
	waitFor(t, "SUCCESS", hasStatus(f, "15:DEPLOYMENT_SUCCESS"))
	_, issued, _ := v.snapshot()
	lines := f.allLogLines(15)
	if len(issued) != 1 || strings.Contains(strings.Join(lines, "\n"), issued[0]) {
		t.Fatalf("token %q leaked into the job log: %q", issued, lines)
	}
	if !containsLine(lines, "debug: VAULT_TOKEN=[redacted] (again: [redacted])") {
		t.Fatalf("expected the echoed token to be redacted, got %q", lines)
	}
}
