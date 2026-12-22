package api

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestPoll_204ReturnsNilJob(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/api/agent/poll" {
			t.Errorf("unexpected request %s %s", r.Method, r.URL.Path)
		}
		if got := r.Header.Get("Authorization"); got != "Bearer agt-1-secret" {
			t.Errorf("Authorization = %q", got)
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	job, err := New(srv.URL, "agt-1-secret", srv.Client()).Poll(context.Background())
	if err != nil {
		t.Fatalf("Poll: %v", err)
	}
	if job != nil {
		t.Fatalf("job = %+v, want nil", job)
	}
}

func TestPoll_200ReturnsJob(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		io.WriteString(w, `{"jobId":42,"environmentName":"env-a","commitSha":"0123456789abcdef0123456789abcdef01234567","requestedBy":"alice",`+
			`"playbookRepository":"ls1intum/artemis-ansible","playbookBranch":"feature/helios-runner-wrappers",`+
			`"playbookPath":"playbooks/helios-runner/artemis-tests-deploy.yml"}`)
	}))
	defer srv.Close()

	job, err := New(srv.URL+"/", "agt-1-secret", srv.Client()).Poll(context.Background())
	if err != nil {
		t.Fatalf("Poll: %v", err)
	}
	want := Job{JobID: 42, EnvironmentName: "env-a", CommitSha: "0123456789abcdef0123456789abcdef01234567", RequestedBy: "alice",
		PlaybookRepository: "ls1intum/artemis-ansible", PlaybookBranch: "feature/helios-runner-wrappers",
		PlaybookPath: "playbooks/helios-runner/artemis-tests-deploy.yml"}
	if job == nil || *job != want {
		t.Fatalf("job = %+v, want %+v", job, want)
	}
}

func TestPoll_nullPlaybookLocationIsEmpty(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		io.WriteString(w, `{"jobId":42,"environmentName":"env-a","commitSha":"0123456789abcdef0123456789abcdef01234567",`+
			`"requestedBy":"alice","playbookRepository":null,"playbookBranch":null,"playbookPath":null}`)
	}))
	defer srv.Close()

	job, err := New(srv.URL, "agt-1-secret", srv.Client()).Poll(context.Background())
	if err != nil {
		t.Fatalf("Poll: %v", err)
	}
	if job.PlaybookRepository != "" || job.PlaybookBranch != "" || job.PlaybookPath != "" {
		t.Fatalf("job = %+v, want an empty playbook location", job)
	}
}

func TestPoll_401IsUnauthorized(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusUnauthorized)
	}))
	defer srv.Close()

	_, err := New(srv.URL, "agt-1-secret", srv.Client()).Poll(context.Background())
	if !IsStatus(err, http.StatusUnauthorized) {
		t.Fatalf("err = %v, want 401", err)
	}
	if Retryable(err) {
		t.Fatal("401 must not be retryable")
	}
}

func TestRegister_storesToken(t *testing.T) {
	var pollAuth string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/agent/register":
			if r.Header.Get("Authorization") != "" {
				t.Errorf("register must not send Authorization")
			}
			var body map[string]string
			if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
				t.Errorf("decode: %v", err)
			}
			if body["enrollmentToken"] != "enr-abc" {
				t.Errorf("enrollmentToken = %q", body["enrollmentToken"])
			}
			io.WriteString(w, `{"agentToken":"agt-7-newsecret","agentName":"test-agent"}`)
		case "/api/agent/poll":
			pollAuth = r.Header.Get("Authorization")
			w.WriteHeader(http.StatusNoContent)
		}
	}))
	defer srv.Close()

	c := New(srv.URL, "", srv.Client())
	token, err := c.Register(context.Background(), "enr-abc")
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	if token != "agt-7-newsecret" {
		t.Fatalf("token = %q", token)
	}
	if _, err := c.Poll(context.Background()); err != nil {
		t.Fatalf("Poll: %v", err)
	}
	if pollAuth != "Bearer agt-7-newsecret" {
		t.Fatalf("poll Authorization = %q, want the registered token", pollAuth)
	}
}

func TestRegister_401(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusUnauthorized)
	}))
	defer srv.Close()
	_, err := New(srv.URL, "", srv.Client()).Register(context.Background(), "enr-used")
	if !IsStatus(err, http.StatusUnauthorized) {
		t.Fatalf("err = %v, want 401", err)
	}
	if strings.Contains(err.Error(), "enr-used") {
		t.Fatal("error must not contain the enrollment token")
	}
}

func TestPostStatus(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/agent/jobs/42/status" {
			t.Errorf("path = %s", r.URL.Path)
		}
		var body map[string]string
		json.NewDecoder(r.Body).Decode(&body)
		if body["status"] != "DEPLOYMENT_SUCCESS" {
			t.Errorf("status = %q", body["status"])
		}
		io.WriteString(w, `{"cancelRequested":true}`)
	}))
	defer srv.Close()
	cancel, err := New(srv.URL, "agt-1-s", srv.Client()).PostStatus(context.Background(), 42, "DEPLOYMENT_SUCCESS")
	if err != nil || !cancel {
		t.Fatalf("cancel=%v err=%v", cancel, err)
	}
}

func TestPostLog_emptyListIsSentAsArray(t *testing.T) {
	var raw string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/agent/jobs/9/log" {
			t.Errorf("path = %s", r.URL.Path)
		}
		b, _ := io.ReadAll(r.Body)
		raw = string(b)
		io.WriteString(w, `{"cancelRequested":false}`)
	}))
	defer srv.Close()
	if _, err := New(srv.URL, "agt-1-s", srv.Client()).PostLog(context.Background(), 9, nil, ""); err != nil {
		t.Fatalf("PostLog: %v", err)
	}
	if raw != `{"lines":[]}` {
		t.Fatalf("body = %s", raw)
	}
	if _, err := New(srv.URL, "agt-1-s", srv.Client()).PostLog(context.Background(), 9, nil, PhaseRunning); err != nil {
		t.Fatalf("PostLog: %v", err)
	}
	if raw != `{"lines":[],"phase":"RUNNING"}` {
		t.Fatalf("body = %s", raw)
	}
}

func TestRetryable(t *testing.T) {
	cases := []struct {
		err  error
		want bool
	}{
		{&StatusError{Code: 500}, true},
		{&StatusError{Code: 503}, true},
		{&StatusError{Code: 429}, true},
		{&StatusError{Code: 404}, false},
		{&StatusError{Code: 409}, false},
		{&StatusError{Code: 401}, false},
		{errors.New("connection refused"), true},
		{context.Canceled, false},
	}
	for _, c := range cases {
		if got := Retryable(c.err); got != c.want {
			t.Errorf("Retryable(%v) = %v, want %v", c.err, got, c.want)
		}
	}
}
