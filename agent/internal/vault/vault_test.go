package vault

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

const (
	roleID   = "role-1234-abcd"
	secretID = "secret-5678-efgh"
	token    = "hvs.test-token-0000"
)

type fakeVault struct {
	srv *httptest.Server

	mu          sync.Mutex
	loginBodies []map[string]string
	revoked     []string // X-Vault-Token of revoke-self calls

	loginCode  int    // non-zero: answer login with this code
	loginReply string // overrides the login body
	revokeCode int
}

func newFakeVault(t *testing.T) *fakeVault {
	f := &fakeVault{}
	f.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		defer f.mu.Unlock()
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/v1/auth/approle/login":
			raw, _ := io.ReadAll(r.Body)
			var body map[string]string
			if err := json.Unmarshal(raw, &body); err != nil {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			f.loginBodies = append(f.loginBodies, body)
			if f.loginCode != 0 {
				w.WriteHeader(f.loginCode)
				// A misbehaving server echoing the request must not leak it.
				io.WriteString(w, `{"errors":["invalid role or secret ID: `+string(raw)+`"]}`)
				return
			}
			if f.loginReply != "" {
				io.WriteString(w, f.loginReply)
				return
			}
			io.WriteString(w, `{"auth":{"client_token":"`+token+`","lease_duration":3600,"renewable":true}}`)
		case r.Method == http.MethodPost && r.URL.Path == "/v1/auth/token/revoke-self":
			f.revoked = append(f.revoked, r.Header.Get("X-Vault-Token"))
			if f.revokeCode != 0 {
				w.WriteHeader(f.revokeCode)
				return
			}
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	t.Cleanup(f.srv.Close)
	return f
}

func writeSecret(t *testing.T, dir, name, content string) string {
	t.Helper()
	p := filepath.Join(dir, name)
	if err := os.WriteFile(p, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	return p
}

func newClient(t *testing.T, address string) Client {
	dir := t.TempDir()
	return Client{
		Address:      address,
		RoleIDFile:   writeSecret(t, dir, "role-id", "  "+roleID+"\n"),
		SecretIDFile: writeSecret(t, dir, "secret-id", secretID+"\n\n"),
	}
}

func assertNoSecrets(t *testing.T, err error) {
	t.Helper()
	if err == nil {
		return
	}
	for _, s := range []string{secretID, roleID, token} {
		if strings.Contains(err.Error(), s) {
			t.Fatalf("error leaks a secret: %v", err)
		}
	}
}

func TestVault_loginAndRevoke(t *testing.T) {
	f := newFakeVault(t)
	c := newClient(t, f.srv.URL+"/") // trailing slash is tolerated
	got, err := c.Login(context.Background())
	if err != nil {
		t.Fatalf("Login: %v", err)
	}
	if got != token {
		t.Fatalf("token = %q, want %q", got, token)
	}
	if err := c.Revoke(context.Background(), got); err != nil {
		t.Fatalf("Revoke: %v", err)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.loginBodies) != 1 || f.loginBodies[0]["role_id"] != roleID || f.loginBodies[0]["secret_id"] != secretID || len(f.loginBodies[0]) != 2 {
		t.Fatalf("login bodies = %v, want one {role_id, secret_id} with trimmed values", f.loginBodies)
	}
	if len(f.revoked) != 1 || f.revoked[0] != token {
		t.Fatalf("revoke-self calls = %q, want one with the token", f.revoked)
	}
}

func TestVault_loginFailureIsError(t *testing.T) {
	f := newFakeVault(t)
	f.loginCode = http.StatusBadRequest
	c := newClient(t, f.srv.URL)
	tok, err := c.Login(context.Background())
	if err == nil || tok != "" {
		t.Fatalf("expected an error, got token %q", tok)
	}
	if !strings.Contains(err.Error(), "400") {
		t.Fatalf("error should name the HTTP status: %v", err)
	}
	assertNoSecrets(t, err)
}

func TestVault_loginWithoutTokenIsError(t *testing.T) {
	f := newFakeVault(t)
	f.loginReply = `{"auth":null}`
	_, err := newClient(t, f.srv.URL).Login(context.Background())
	if err == nil {
		t.Fatal("expected an error for a reply without client_token")
	}
}

func TestVault_unreachableIsError(t *testing.T) {
	f := newFakeVault(t)
	url := f.srv.URL
	f.srv.Close()
	_, err := newClient(t, url).Login(context.Background())
	if err == nil {
		t.Fatal("expected an error for an unreachable Vault")
	}
	assertNoSecrets(t, err)
}

func TestVault_missingOrEmptyCredentialFileIsError(t *testing.T) {
	f := newFakeVault(t)
	c := newClient(t, f.srv.URL)
	c.SecretIDFile = filepath.Join(t.TempDir(), "missing")
	if _, err := c.Login(context.Background()); err == nil || !strings.Contains(err.Error(), "secret_id") {
		t.Fatalf("expected an error about the secret_id file, got %v", err)
	}
	c = newClient(t, f.srv.URL)
	c.RoleIDFile = writeSecret(t, t.TempDir(), "empty", " \n")
	if _, err := c.Login(context.Background()); err == nil || !strings.Contains(err.Error(), "role_id") {
		t.Fatalf("expected an error about the empty role_id file, got %v", err)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.loginBodies) != 0 {
		t.Fatalf("Vault must not be called without credentials, got %v", f.loginBodies)
	}
}

func TestVault_errorNeverContainsSecretID(t *testing.T) {
	for _, code := range []int{http.StatusBadRequest, http.StatusForbidden, http.StatusInternalServerError} {
		f := newFakeVault(t)
		f.loginCode = code
		_, err := newClient(t, f.srv.URL).Login(context.Background())
		if err == nil {
			t.Fatalf("HTTP %d: expected an error", code)
		}
		assertNoSecrets(t, err)
	}
}

func TestVault_revokeFailureIsErrorWithoutToken(t *testing.T) {
	f := newFakeVault(t)
	f.revokeCode = http.StatusForbidden
	err := newClient(t, f.srv.URL).Revoke(context.Background(), token)
	if err == nil || !strings.Contains(err.Error(), "403") {
		t.Fatalf("expected an HTTP 403 error, got %v", err)
	}
	assertNoSecrets(t, err)
}

func TestVault_requestsAreBounded(t *testing.T) {
	block := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		select {
		case <-block:
		case <-r.Context().Done():
		}
	}))
	defer srv.Close()
	defer close(block)
	c := newClient(t, srv.URL)
	c.Timeout = 100 * time.Millisecond
	start := time.Now()
	if _, err := c.Login(context.Background()); err == nil {
		t.Fatal("expected a timeout error")
	}
	if time.Since(start) > 5*time.Second {
		t.Fatalf("login was not bounded: %v", time.Since(start))
	}
}

func TestVault_refusesRedirectToAnotherHost(t *testing.T) {
	other := newFakeVault(t)
	redirector := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, other.srv.URL+r.URL.Path, http.StatusTemporaryRedirect) // nosemgrep: go.lang.security.injection.open-redirect.open-redirect (deliberate test redirect)
	}))
	t.Cleanup(redirector.Close)
	// 127.0.0.1 and localhost are different hosts as far as a redirect is concerned.
	target := strings.Replace(redirector.URL, "127.0.0.1", "localhost", 1)
	redirector2 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, target+r.URL.Path, http.StatusPermanentRedirect) // nosemgrep: go.lang.security.injection.open-redirect.open-redirect (deliberate test redirect)
	}))
	t.Cleanup(redirector2.Close)

	for _, address := range []string{redirector.URL, redirector2.URL} {
		c := newClient(t, address)
		_, err := c.Login(context.Background())
		if err == nil || !strings.Contains(err.Error(), "redirect") {
			t.Fatalf("login via %s: expected a refused redirect, got %v", address, err)
		}
		assertNoSecrets(t, err)
		if err := c.Revoke(context.Background(), token); err == nil {
			t.Fatalf("revoke via %s followed a cross-host redirect", address)
		}
	}
	other.mu.Lock()
	defer other.mu.Unlock()
	if len(other.loginBodies) != 0 || len(other.revoked) != 0 {
		t.Fatalf("credentials reached the redirect target: logins=%d revokes=%q", len(other.loginBodies), other.revoked)
	}
}

func TestVault_followsSameHostRedirect(t *testing.T) {
	f := newFakeVault(t)
	mux := http.NewServeMux()
	var srv *httptest.Server
	mux.HandleFunc("/old/v1/auth/approle/login", func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, srv.URL+"/v1/auth/approle/login", http.StatusTemporaryRedirect)
	})
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		f.srv.Config.Handler.ServeHTTP(w, r)
	})
	srv = httptest.NewServer(mux)
	t.Cleanup(srv.Close)

	got, err := newClient(t, srv.URL+"/old").Login(context.Background())
	if err != nil || got != token {
		t.Fatalf("Login via same-host redirect = %q, %v", got, err)
	}
}
