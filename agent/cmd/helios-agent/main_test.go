package main

import (
	"bytes"
	"context"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"helios-agent/internal/api"
)

func registerServer(t *testing.T, calls *int) *httptest.Server {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		*calls++
		if r.URL.Path != "/api/agent/register" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		io.WriteString(w, `{"agentToken":"agt-3-supersecret","agentName":"a"}`)
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestObtainToken_registersAndWritesTokenFile0600(t *testing.T) {
	var calls int
	srv := registerServer(t, &calls)
	tokenFile := filepath.Join(t.TempDir(), "state", "token")
	var logBuf bytes.Buffer
	client := api.New(srv.URL, "", srv.Client())

	token, err := obtainToken(context.Background(), client, tokenFile, "enr-onetime", log.New(&logBuf, "", 0))
	if err != nil {
		t.Fatalf("obtainToken: %v", err)
	}
	if token != "agt-3-supersecret" || calls != 1 {
		t.Fatalf("token=%q calls=%d", token, calls)
	}
	info, err := os.Stat(tokenFile)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("token file mode = %v, want 0600", info.Mode().Perm())
	}
	content, _ := os.ReadFile(tokenFile)
	if strings.TrimSpace(string(content)) != "agt-3-supersecret" {
		t.Fatalf("token file content = %q", content)
	}
	if strings.Contains(logBuf.String(), "supersecret") || strings.Contains(logBuf.String(), "enr-onetime") {
		t.Fatalf("a token leaked into the log: %q", logBuf.String())
	}
}

func TestObtainToken_existingTokenFileWinsOverEnrollment(t *testing.T) {
	var calls int
	srv := registerServer(t, &calls)
	tokenFile := filepath.Join(t.TempDir(), "token")
	if err := os.WriteFile(tokenFile, []byte("agt-1-existing\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	token, err := obtainToken(context.Background(), api.New(srv.URL, "", srv.Client()), tokenFile, "enr-ignored", log.New(io.Discard, "", 0))
	if err != nil {
		t.Fatalf("obtainToken: %v", err)
	}
	if token != "agt-1-existing" || calls != 0 {
		t.Fatalf("token=%q calls=%d, want existing token and no registration", token, calls)
	}
}

func TestObtainToken_noTokenAndNoEnrollmentFails(t *testing.T) {
	_, err := obtainToken(context.Background(), api.New("http://127.0.0.1:1", "", nil),
		filepath.Join(t.TempDir(), "token"), "", log.New(io.Discard, "", 0))
	if err == nil || !strings.Contains(err.Error(), "HELIOS_ENROLLMENT_TOKEN") {
		t.Fatalf("err = %v", err)
	}
}

func TestObtainToken_rejectedEnrollmentFails(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusUnauthorized)
	}))
	defer srv.Close()
	tokenFile := filepath.Join(t.TempDir(), "token")
	_, err := obtainToken(context.Background(), api.New(srv.URL, "", srv.Client()), tokenFile, "enr-used", log.New(io.Discard, "", 0))
	if err == nil {
		t.Fatal("expected an error")
	}
	if _, statErr := os.Stat(tokenFile); statErr == nil {
		t.Fatal("token file must not be written after a rejected enrollment")
	}
}

func TestRunMain_configErrorExitsNonZero(t *testing.T) {
	bad := filepath.Join(t.TempDir(), "config.yaml")
	os.WriteFile(bad, []byte("helios_url: x\n"), 0o600)
	if code := runMain([]string{"-config", bad}, io.Discard); code == 0 {
		t.Fatal("expected a non-zero exit code for an invalid configuration")
	}
	if code := runMain([]string{}, io.Discard); code == 0 {
		t.Fatal("expected a non-zero exit code without -config")
	}
}
