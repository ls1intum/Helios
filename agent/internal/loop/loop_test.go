package loop

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"helios-agent/internal/api"
	"helios-agent/internal/config"
	"helios-agent/internal/runner"
)

const goodSha = "0123456789abcdef0123456789abcdef01234567"

// ---------------------------------------------------------------- fake Helios

type logCall struct {
	JobID int64
	Lines []string
	Phase string
}

type fakeHelios struct {
	t   *testing.T
	srv *httptest.Server

	mu       sync.Mutex
	jobs     []api.Job
	polls    int
	statuses []string // "jobID:STATUS" of accepted (200) status calls
	attempts int      // all status calls including failed ones
	logs     []logCall
	events   []string // accepted calls in order: "log:<id>:<n>", "status:<id>:<s>"

	// failures consumed one per call: "close" (network error), or an HTTP code like "503".
	failStatus []string
	failLog    []string
	pollCode   int // if non-zero, every poll answers this code

	cancelRequested atomic.Bool
	hangLog         atomic.Bool // log requests hang until the client gives up
	hangDone        chan struct{}
	pollWhileBusy   func() bool // returns true if a poll arrived while a job was running
}

func newFakeHelios(t *testing.T, jobs ...api.Job) *fakeHelios {
	f := &fakeHelios{t: t, jobs: jobs, hangDone: make(chan struct{})}
	f.srv = httptest.NewServer(http.HandlerFunc(f.handle))
	t.Cleanup(f.srv.Close)
	t.Cleanup(func() { close(f.hangDone) }) // runs before Close: release hanging handlers
	return f
}

func (f *fakeHelios) client() *api.Client {
	return api.New(f.srv.URL, "agt-1-secret", f.srv.Client())
}

func (f *fakeHelios) fail(w http.ResponseWriter, how string) {
	if how == "close" {
		hj, ok := w.(http.Hijacker)
		if !ok {
			f.t.Error("cannot hijack")
			return
		}
		conn, _, err := hj.Hijack()
		if err == nil {
			conn.Close()
		}
		return
	}
	code, _ := strconv.Atoi(how)
	w.WriteHeader(code)
}

func (f *fakeHelios) handle(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("Authorization") != "Bearer agt-1-secret" {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	if f.hangLog.Load() && strings.HasSuffix(r.URL.Path, "/log") {
		select {
		case <-r.Context().Done():
		case <-f.hangDone:
		}
		return
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	switch {
	case r.URL.Path == "/api/agent/poll":
		f.polls++
		if f.pollWhileBusy != nil && f.pollWhileBusy() {
			f.t.Error("poll while a job was running")
		}
		if f.pollCode != 0 {
			w.WriteHeader(f.pollCode)
			return
		}
		if len(f.jobs) == 0 {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		job := f.jobs[0]
		f.jobs = f.jobs[1:]
		json.NewEncoder(w).Encode(job)
	case strings.HasSuffix(r.URL.Path, "/status"):
		f.attempts++
		if len(f.failStatus) > 0 {
			how := f.failStatus[0]
			f.failStatus = f.failStatus[1:]
			f.fail(w, how)
			return
		}
		var body struct{ Status string }
		json.NewDecoder(r.Body).Decode(&body)
		id := jobID(r.URL.Path)
		f.statuses = append(f.statuses, fmt.Sprintf("%d:%s", id, body.Status))
		f.events = append(f.events, fmt.Sprintf("status:%d:%s", id, body.Status))
		fmt.Fprintf(w, `{"cancelRequested":%v}`, f.cancelRequested.Load())
	case strings.HasSuffix(r.URL.Path, "/log"):
		raw, _ := io.ReadAll(r.Body)
		if len(raw) > 64*1024 {
			f.t.Errorf("log request of %d bytes exceeds 64 KiB", len(raw))
			w.WriteHeader(http.StatusRequestEntityTooLarge)
			return
		}
		if len(f.failLog) > 0 {
			how := f.failLog[0]
			f.failLog = f.failLog[1:]
			f.fail(w, how)
			return
		}
		var body struct {
			Lines []string
			Phase string
		}
		if err := json.Unmarshal(raw, &body); err != nil {
			f.t.Errorf("bad log body %s", raw)
		}
		if body.Lines == nil {
			f.t.Errorf("lines must be an array, got %s", raw)
		}
		id := jobID(r.URL.Path)
		f.logs = append(f.logs, logCall{id, body.Lines, body.Phase})
		f.events = append(f.events, fmt.Sprintf("log:%d:%d", id, len(body.Lines)))
		fmt.Fprintf(w, `{"cancelRequested":%v}`, f.cancelRequested.Load())
	default:
		w.WriteHeader(http.StatusNotFound)
	}
}

func jobID(path string) int64 {
	parts := strings.Split(path, "/") // /api/agent/jobs/{id}/...
	id, _ := strconv.ParseInt(parts[4], 10, 64)
	return id
}

func (f *fakeHelios) snapshot() (statuses []string, logs []logCall, events []string, polls, attempts int) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.statuses...), append([]logCall(nil), f.logs...),
		append([]string(nil), f.events...), f.polls, f.attempts
}

func (f *fakeHelios) allLogLines(jobID int64) []string {
	_, logs, _, _, _ := f.snapshot()
	var out []string
	for _, l := range logs {
		if l.JobID == jobID {
			out = append(out, l.Lines...)
		}
	}
	return out
}

// ---------------------------------------------------------------- helpers

func testConfig(t *testing.T) config.Config {
	return config.Config{
		HeliosURL:       "http://unused",
		TokenFile:       filepath.Join(t.TempDir(), "token"),
		PollInterval:    10 * time.Millisecond,
		RepositoriesDir: "/var/lib/helios-agent/repositories",
		Environments: map[string]config.EnvConfig{
			"env-a": {Repository: testRepository, Inventory: "hosts", InventoryGroup: "group_a", Timeout: time.Minute},
			"env-b": {Repository: testRepository, Inventory: "hosts", InventoryGroup: "group_b", Timeout: time.Minute,
				GitHubTokenFile: "/etc/helios-agent/github-token"},
		},
	}
}

// The playbook location every testJob carries.
const (
	testRepository = "ls1intum/artemis-ansible"
	testBranch     = "feature/helios-runner-wrappers"
	testPlaybook   = "playbooks/helios-runner/deploy.yml"
)

// testJob returns a job with the test playbook location.
func testJob(id int64, environment, sha string) api.Job {
	return api.Job{
		JobID: id, EnvironmentName: environment, CommitSha: sha,
		PlaybookRepository: testRepository, PlaybookBranch: testBranch, PlaybookPath: testPlaybook,
	}
}

// testRevision is what the fake repository sync reports.
const testRevision = "fedcba9876543210fedcba9876543210fedcba98"

// fakeClone is the directory the fake repository sync returns; it contains
// testPlaybook. Set up by TestMain.
var fakeClone string

func TestMain(m *testing.M) {
	dir, err := os.MkdirTemp("", "helios-agent-loop-test")
	if err != nil {
		panic(err)
	}
	if fakeClone, err = filepath.EvalSymlinks(dir); err != nil {
		panic(err)
	}
	if err := os.MkdirAll(filepath.Join(fakeClone, filepath.Dir(testPlaybook)), 0o755); err != nil {
		panic(err)
	}
	if err := os.WriteFile(filepath.Join(fakeClone, testPlaybook), []byte("- hosts: all\n"), 0o644); err != nil {
		panic(err)
	}
	code := m.Run()
	os.RemoveAll(dir)
	os.Exit(code)
}

func fakeSync(_ context.Context, baseDir, repository, branch, tokenFile string) (string, string, error) {
	return fakeClone, testRevision, nil
}

// syncCall records the arguments of one SyncRepo call.
type syncCall struct{ baseDir, repository, branch, tokenFile string }

// recordingSync returns a SyncRepo that behaves like fakeSync and records its calls.
func recordingSync() (SyncFunc, func() []syncCall) {
	var mu sync.Mutex
	var calls []syncCall
	return func(ctx context.Context, baseDir, repository, branch, tokenFile string) (string, string, error) {
			mu.Lock()
			calls = append(calls, syncCall{baseDir, repository, branch, tokenFile})
			mu.Unlock()
			return fakeSync(ctx, baseDir, repository, branch, tokenFile)
		}, func() []syncCall {
			mu.Lock()
			defer mu.Unlock()
			return append([]syncCall(nil), calls...)
		}
}

func fastOptions(run RunFunc) Options {
	return Options{
		Run:               run,
		SyncRepo:          fakeSync,
		LogInterval:       5 * time.Millisecond,
		HeartbeatInterval: time.Hour,
		MinBackoff:        5 * time.Millisecond,
		MaxBackoff:        20 * time.Millisecond,
		Logger:            log.New(io.Discard, "", 0),
	}
}

// start runs the loop in the background and returns a stop function that
// cancels it and waits for it to return.
func start(t *testing.T, cfg config.Config, f *fakeHelios, opts Options) (stop func()) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- RunWithOptions(ctx, cfg, f.client(), opts) }()
	stopped := false
	stop = func() {
		if stopped {
			return
		}
		stopped = true
		cancel()
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			t.Fatal("loop did not stop")
		}
	}
	t.Cleanup(stop)
	return stop
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(2 * time.Millisecond)
	}
}

func neverRun(t *testing.T) RunFunc {
	return func(_ context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		t.Errorf("runner must not be called, got %+v", spec)
		return runner.Failed, nil
	}
}

func hasStatus(f *fakeHelios, want string) func() bool {
	return func() bool {
		s, _, _, _, _ := f.snapshot()
		for _, x := range s {
			if x == want {
				return true
			}
		}
		return false
	}
}

func containsLine(lines []string, sub string) bool {
	for _, l := range lines {
		if strings.Contains(l, sub) {
			return true
		}
	}
	return false
}

// ---------------------------------------------------------------- tests

func TestLoop_unknownEnvironment_postsFailed(t *testing.T) {
	job := testJob(1, "env-unknown", goodSha)
	job.RequestedBy = "alice"
	f := newFakeHelios(t, job)
	start(t, testConfig(t), f, fastOptions(neverRun(t)))
	waitFor(t, "FAILED status", hasStatus(f, "1:FAILED"))
	if !containsLine(f.allLogLines(1), "allow-list") {
		t.Fatalf("expected a log line explaining the rejection, got %q", f.allLogLines(1))
	}
}

func neverSync(t *testing.T) SyncFunc {
	return func(_ context.Context, baseDir, repository, branch, tokenFile string) (string, string, error) {
		t.Errorf("the repository must not be fetched, got %s %s", repository, branch)
		return "", "", fmt.Errorf("unexpected sync")
	}
}

func TestLoop_rejectsJobWithoutPlaybook(t *testing.T) {
	job := testJob(1, "env-a", goodSha)
	job.PlaybookRepository, job.PlaybookBranch, job.PlaybookPath = "", "", ""
	opts := fastOptions(neverRun(t))
	opts.SyncRepo = neverSync(t)
	f := newFakeHelios(t, job)
	start(t, testConfig(t), f, opts)
	waitFor(t, "FAILED status", hasStatus(f, "1:FAILED"))
	if !containsLine(f.allLogLines(1), "no Ansible playbook is set for this environment in Helios") {
		t.Fatalf("expected a log line explaining the rejection, got %q", f.allLogLines(1))
	}
}

func TestLoop_rejectsIncompletePlaybookLocation(t *testing.T) {
	job := testJob(1, "env-a", goodSha)
	job.PlaybookBranch = ""
	opts := fastOptions(neverRun(t))
	opts.SyncRepo = neverSync(t)
	f := newFakeHelios(t, job)
	start(t, testConfig(t), f, opts)
	waitFor(t, "FAILED status", hasStatus(f, "1:FAILED"))
	if !containsLine(f.allLogLines(1), "incomplete") {
		t.Fatalf("expected a log line explaining the rejection, got %q", f.allLogLines(1))
	}
}

func TestLoop_rejectsRepositoryNotAllowed(t *testing.T) {
	job := testJob(1, "env-a", goodSha)
	job.PlaybookRepository = "other/repo"
	opts := fastOptions(neverRun(t))
	opts.SyncRepo = neverSync(t)
	f := newFakeHelios(t, job)
	start(t, testConfig(t), f, opts)
	waitFor(t, "FAILED status", hasStatus(f, "1:FAILED"))
	if !containsLine(f.allLogLines(1), `repository "other/repo" is not allowed for env-a`) {
		t.Fatalf("expected a log line explaining the rejection, got %q", f.allLogLines(1))
	}
}

func TestLoop_acceptsRepositoryCaseInsensitive(t *testing.T) {
	job := testJob(1, "env-a", goodSha)
	job.PlaybookRepository = "LS1Intum/Artemis-Ansible"
	syncRepo, calls := recordingSync()
	opts := fastOptions(func(context.Context, runner.RunSpec, func(string)) (runner.Result, error) {
		return runner.Success, nil
	})
	opts.SyncRepo = syncRepo
	f := newFakeHelios(t, job)
	start(t, testConfig(t), f, opts)
	waitFor(t, "SUCCESS", hasStatus(f, "1:DEPLOYMENT_SUCCESS"))
	// One clone per repository whatever the case in Helios: the configured name is fetched.
	if c := calls(); len(c) != 1 || c[0].repository != testRepository {
		t.Fatalf("sync calls = %+v, want one for %s", c, testRepository)
	}
}

func TestLoop_rejectsInvalidBranchOrPath(t *testing.T) {
	cases := []struct{ branch, path, want string }{
		{"-x", testPlaybook, "branch"},
		{"a..b", testPlaybook, "branch"},
		{"main; touch x", testPlaybook, "branch"},
		{testBranch, "../x.yml", "playbook path"},
		{testBranch, "/etc/x.yml", "playbook path"},
		{testBranch, "site.txt", "playbook path"},
	}
	for i, tc := range cases {
		id := int64(i + 1)
		job := testJob(id, "env-a", goodSha)
		job.PlaybookBranch, job.PlaybookPath = tc.branch, tc.path
		opts := fastOptions(neverRun(t))
		opts.SyncRepo = neverSync(t)
		f := newFakeHelios(t, job)
		stop := start(t, testConfig(t), f, opts)
		waitFor(t, fmt.Sprintf("FAILED for %q %q", tc.branch, tc.path), hasStatus(f, fmt.Sprintf("%d:FAILED", id)))
		if !containsLine(f.allLogLines(id), tc.want) || !containsLine(f.allLogLines(id), "nothing was executed") {
			t.Fatalf("%q %q: expected a log line about the %s, got %q", tc.branch, tc.path, tc.want, f.allLogLines(id))
		}
		stop()
	}
}

func TestLoop_runsPlaybookFromJob(t *testing.T) {
	var specs []runner.RunSpec
	var mu sync.Mutex
	run := func(_ context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		mu.Lock()
		specs = append(specs, spec)
		mu.Unlock()
		return runner.Success, nil
	}
	syncRepo, calls := recordingSync()
	opts := fastOptions(run)
	opts.SyncRepo = syncRepo
	f := newFakeHelios(t, testJob(1, "env-a", goodSha), testJob(2, "env-b", goodSha))
	start(t, testConfig(t), f, opts)
	waitFor(t, "both jobs", func() bool {
		return hasStatus(f, "1:DEPLOYMENT_SUCCESS")() && hasStatus(f, "2:DEPLOYMENT_SUCCESS")()
	})
	wantCalls := []syncCall{
		{"/var/lib/helios-agent/repositories", testRepository, testBranch, ""},
		{"/var/lib/helios-agent/repositories", testRepository, testBranch, "/etc/helios-agent/github-token"},
	}
	if c := calls(); len(c) != 2 || c[0] != wantCalls[0] || c[1] != wantCalls[1] {
		t.Fatalf("sync calls = %+v, want %+v", c, wantCalls)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(specs) != 2 {
		t.Fatalf("%d runs, want 2", len(specs))
	}
	if specs[0].RepoDir != fakeClone || specs[0].Playbook != filepath.Join(fakeClone, testPlaybook) || specs[0].Inventory != "hosts" {
		t.Fatalf("spec = %+v, want the playbook %s in %s", specs[0], testPlaybook, fakeClone)
	}
	lines := f.allLogLines(1)
	if !containsLine(lines, "playbook repository "+testRepository+" at "+testRevision+" (branch "+testBranch+")") {
		t.Fatalf("log does not name repository, branch and revision: %q", lines)
	}
	if !containsLine(lines, "playbook "+testPlaybook) {
		t.Fatalf("log does not name the playbook: %q", lines)
	}
}

func TestLoop_playbookMissingInClone_postsFailedWithoutRunning(t *testing.T) {
	job := testJob(1, "env-a", goodSha)
	job.PlaybookPath = "playbooks/missing.yml"
	f := newFakeHelios(t, job)
	start(t, testConfig(t), f, fastOptions(neverRun(t)))
	waitFor(t, "FAILED", hasStatus(f, "1:FAILED"))
	if lines := f.allLogLines(1); !containsLine(lines, "playbooks/missing.yml") || !containsLine(lines, "nothing was executed") {
		t.Fatalf("expected a log line naming the missing playbook, got %q", lines)
	}
}

func TestLoop_reportsRunningPhaseOnlyOnceThePlaybookRuns(t *testing.T) {
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		logf("ok")
		return runner.Success, nil
	}
	f := newFakeHelios(t,
		testJob(1, "env-unknown", goodSha),
		testJob(2, "env-a", goodSha))
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "success of job 2", hasStatus(f, "2:"+api.StatusSuccess))
	_, logs, _, _, _ := f.snapshot()
	running := false
	for _, c := range logs {
		switch {
		case c.JobID == 1 && c.Phase != "":
			t.Fatalf("rejected job reported phase %q", c.Phase)
		case c.JobID == 2 && c.Phase == api.PhaseRunning:
			running = true
		}
	}
	if !running {
		t.Fatalf("job 2 never reported %s: %+v", api.PhaseRunning, logs)
	}
}

func TestLoop_badSha_postsFailedWithoutRunning(t *testing.T) {
	for i, bad := range []string{"", "HEAD", "0123456789ABCDEF0123456789ABCDEF01234567", goodSha[:39], goodSha + "0", "--version", goodSha[:38] + "\n0"} {
		id := int64(i + 1)
		f := newFakeHelios(t, testJob(id, "env-a", bad))
		stop := start(t, testConfig(t), f, fastOptions(neverRun(t)))
		waitFor(t, "FAILED status for sha "+strconv.Quote(bad), hasStatus(f, fmt.Sprintf("%d:FAILED", id)))
		if !containsLine(f.allLogLines(id), "commit") {
			t.Fatalf("expected a log line explaining the rejection, got %q", f.allLogLines(id))
		}
		stop()
	}
}

func TestLoop_neverExecutesAnythingFromJobPayload(t *testing.T) {
	marker := filepath.Join(t.TempDir(), "x")
	f := newFakeHelios(t,
		testJob(1, "env-a; touch "+marker, goodSha),
		testJob(2, "$(touch "+marker+")", goodSha),
		testJob(3, "env-a", goodSha+"; touch "+marker),
		testJob(4, "../env-a", goodSha),
	)
	start(t, testConfig(t), f, fastOptions(neverRun(t)))
	for id := 1; id <= 4; id++ {
		waitFor(t, fmt.Sprintf("job %d FAILED", id), hasStatus(f, fmt.Sprintf("%d:FAILED", id)))
	}
	if _, err := os.Stat(marker); err == nil {
		t.Fatal("something from the job payload was executed")
	}
}

func TestLoop_runsJobsSerially(t *testing.T) {
	var active, maxActive, calls atomic.Int32
	var specs []runner.RunSpec
	var mu sync.Mutex
	run := func(_ context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		n := active.Add(1)
		defer active.Add(-1)
		if n > maxActive.Load() {
			maxActive.Store(n)
		}
		calls.Add(1)
		mu.Lock()
		specs = append(specs, spec)
		mu.Unlock()
		for i := 0; i < 3; i++ {
			logf(fmt.Sprintf("%s output %d", spec.EnvironmentName, i))
			time.Sleep(15 * time.Millisecond)
		}
		return runner.Success, nil
	}
	f := newFakeHelios(t,
		testJob(1, "env-a", goodSha),
		testJob(2, "env-b", goodSha),
	)
	f.pollWhileBusy = func() bool { return active.Load() > 0 }
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "both jobs to finish", func() bool {
		return hasStatus(f, "1:DEPLOYMENT_SUCCESS")() && hasStatus(f, "2:DEPLOYMENT_SUCCESS")()
	})
	if maxActive.Load() != 1 {
		t.Fatalf("jobs ran concurrently (max %d)", maxActive.Load())
	}

	// All output of a job reaches Helios before its terminal status, and job 1 ends before job 2 starts.
	_, _, events, _, _ := f.snapshot()
	status1 := indexOf(events, "status:1:DEPLOYMENT_SUCCESS")
	for i, e := range events {
		if strings.HasPrefix(e, "log:2:") && i < status1 {
			t.Fatalf("job 2 logged before job 1 finished: %q", events)
		}
	}
	for _, id := range []int64{1, 2} {
		lines := f.allLogLines(id)
		env := map[int64]string{1: "env-a", 2: "env-b"}[id]
		for i := 0; i < 3; i++ {
			if !containsLine(lines, fmt.Sprintf("%s output %d", env, i)) {
				t.Fatalf("job %d: missing output line %d in %q", id, i, lines)
			}
		}
		last := -1
		for i, e := range events {
			if strings.HasPrefix(e, fmt.Sprintf("log:%d:", id)) {
				last = i
			}
		}
		if last > indexOf(events, fmt.Sprintf("status:%d:DEPLOYMENT_SUCCESS", id)) {
			t.Fatalf("job %d: log sent after the terminal status: %q", id, events)
		}
	}

	mu.Lock()
	defer mu.Unlock()
	want := runner.RunSpec{
		EnvironmentName: "env-a", CommitSha: goodSha, RepoDir: fakeClone,
		Playbook: filepath.Join(fakeClone, testPlaybook), Inventory: "hosts",
		Environment: config.EnvConfig{Repository: testRepository, Inventory: "hosts", InventoryGroup: "group_a", Timeout: time.Minute},
	}
	got := specs[0]
	if got.EnvironmentName != want.EnvironmentName || got.CommitSha != want.CommitSha || got.RepoDir != want.RepoDir ||
		got.Playbook != want.Playbook || got.Inventory != want.Inventory || got.Environment != want.Environment {
		t.Fatalf("spec = %+v, want %+v", got, want)
	}
}

func indexOf(list []string, s string) int {
	for i, x := range list {
		if x == s {
			return i
		}
	}
	return -1
}

func TestLoop_failedRunPostsFailed(t *testing.T) {
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		logf("fatal: something broke")
		return runner.Failed, fmt.Errorf("exit status 2")
	}
	f := newFakeHelios(t, testJob(5, "env-a", goodSha))
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "FAILED", hasStatus(f, "5:FAILED"))
	if !containsLine(f.allLogLines(5), "exit status 2") {
		t.Fatalf("expected the failure reason in the log, got %q", f.allLogLines(5))
	}
}

func TestLoop_quietJob_sendsHeartbeat(t *testing.T) {
	clock := newFakeClock()
	started := make(chan struct{})
	release := make(chan struct{})
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		close(started)
		select {
		case <-release:
			return runner.Success, nil
		case <-ctx.Done():
			return runner.Cancelled, ctx.Err()
		}
	}
	f := newFakeHelios(t, testJob(7, "env-a", goodSha))
	opts := fastOptions(run)
	opts.Clock = clock
	opts.LogInterval = 2 * time.Second
	opts.HeartbeatInterval = 0 // the default
	start(t, testConfig(t), f, opts)

	<-started
	for i := 0; i < 10; i++ { // 20 s of fake time in 2 s ticks
		clock.Advance(2 * time.Second)
	}
	close(release)
	waitFor(t, "SUCCESS", hasStatus(f, "7:DEPLOYMENT_SUCCESS"))

	_, logs, _, _, _ := f.snapshot()
	heartbeats := 0
	for _, l := range logs {
		if l.JobID == 7 && len(l.Lines) == 0 {
			heartbeats++
		}
	}
	// A heartbeat about every 5 s, so a cancel reaches a quiet job quickly.
	if heartbeats < 3 {
		t.Fatalf("got %d heartbeats in 20 s of silence, want >= 3 (logs: %+v)", heartbeats, logs)
	}
}

func TestLoop_cancelFlag_postsCancelled(t *testing.T) {
	f := newFakeHelios(t, testJob(3, "env-a", goodSha))
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		f.cancelRequested.Store(true) // cancelled while the playbook runs
		logf("working")
		<-ctx.Done()
		return runner.Cancelled, ctx.Err()
	}
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "CANCELLED", hasStatus(f, "3:CANCELLED"))
}

func TestLoop_cancelFlag_stopsThePlaybookBeforeTheBacklogIsSent(t *testing.T) {
	f := newFakeHelios(t, testJob(3, "env-a", goodSha))
	logCalls := func() int {
		_, logs, _, _, _ := f.snapshot()
		return len(logs)
	}
	var atCancel, atStop int
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		// A backlog of several 64 KiB batches, then a cancel in Helios.
		line := strings.Repeat("x", 1023)
		for i := 0; i < 4*runner.MaxBatchBytes/1024; i++ {
			logf(line)
		}
		atCancel = logCalls()
		f.cancelRequested.Store(true)
		<-ctx.Done()
		atStop = logCalls()
		return runner.Cancelled, ctx.Err()
	}
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "CANCELLED", hasStatus(f, "3:CANCELLED"))
	if got := atStop - atCancel; got != 1 {
		t.Fatalf("%d log requests between the cancel and stopping the playbook, want 1 (the one answered with the cancel)", got)
	}
	if lines := f.allLogLines(3); len(lines) < 4*runner.MaxBatchBytes/1024 {
		t.Fatalf("only %d of the buffered lines reached Helios after the cancel", len(lines))
	}
}

func TestLoop_cancelFlag_viaHeartbeat(t *testing.T) {
	f := newFakeHelios(t, testJob(3, "env-a", goodSha))
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		f.cancelRequested.Store(true) // cancelled while the playbook runs
		<-ctx.Done()                  // silent until cancelled
		return runner.Cancelled, ctx.Err()
	}
	opts := fastOptions(run)
	opts.HeartbeatInterval = 20 * time.Millisecond
	start(t, testConfig(t), f, opts)
	waitFor(t, "CANCELLED", hasStatus(f, "3:CANCELLED"))
}

func TestLoop_heliosDown_buffersAndResendsTerminalStatus(t *testing.T) {
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		for i := 0; i < 20; i++ {
			logf(fmt.Sprintf("line %d", i))
			time.Sleep(time.Millisecond)
		}
		return runner.Success, nil
	}
	f := newFakeHelios(t, testJob(11, "env-a", goodSha))
	f.failLog = []string{"close", "503", "close", "502", "503", "close"}
	f.failStatus = []string{"close", "503", "close", "500"}
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "SUCCESS after Helios is back", hasStatus(f, "11:DEPLOYMENT_SUCCESS"))

	lines := f.allLogLines(11)
	for i := 0; i < 20; i++ {
		if !containsLine(lines, fmt.Sprintf("line %d", i)) {
			t.Fatalf("line %d lost while Helios was down: %q", i, lines)
		}
	}
	statuses, _, events, _, attempts := f.snapshot()
	if len(statuses) != 1 || attempts != 5 {
		t.Fatalf("statuses=%q attempts=%d, want exactly one accepted status after 4 failures", statuses, attempts)
	}
	lastLog := -1
	for i, e := range events {
		if strings.HasPrefix(e, "log:11:") {
			lastLog = i
		}
	}
	if lastLog > indexOf(events, "status:11:DEPLOYMENT_SUCCESS") {
		t.Fatalf("log sent after terminal status: %q", events)
	}
}

func TestLoop_status409_stopsRetrying(t *testing.T) {
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		return runner.Success, nil
	}
	f := newFakeHelios(t, testJob(4, "env-a", goodSha))
	f.failStatus = []string{"409"}
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "a poll after the job", func() bool {
		_, _, _, polls, attempts := f.snapshot()
		return attempts == 1 && polls >= 3
	})
	_, _, _, _, attempts := f.snapshot()
	if attempts != 1 {
		t.Fatalf("status attempts = %d, want 1 (409 means already finalized)", attempts)
	}
}

func TestLoop_status404_stopsRetrying(t *testing.T) {
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		return runner.Success, nil
	}
	f := newFakeHelios(t, testJob(4, "env-a", goodSha))
	f.failStatus = []string{"404"}
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "a poll after the job", func() bool {
		_, _, _, polls, attempts := f.snapshot()
		return attempts == 1 && polls >= 3
	})
	_, _, _, _, attempts := f.snapshot()
	if attempts != 1 {
		t.Fatalf("status attempts = %d, want 1 (404 means not ours)", attempts)
	}
}

func TestLoop_poll401_backsOffWithoutExiting(t *testing.T) {
	f := newFakeHelios(t)
	f.pollCode = http.StatusUnauthorized
	opts := fastOptions(neverRun(t))
	opts.MinBackoff = 40 * time.Millisecond
	opts.MaxBackoff = 80 * time.Millisecond
	var logBuf syncBuffer
	opts.Logger = log.New(&logBuf, "", 0)
	cfg := testConfig(t)
	cfg.PollInterval = time.Millisecond
	ctx, cancel := context.WithTimeout(context.Background(), 400*time.Millisecond)
	defer cancel()
	err := RunWithOptions(ctx, cfg, f.client(), opts)
	if err != nil && err != context.DeadlineExceeded && err != context.Canceled {
		t.Fatalf("loop returned %v", err)
	}
	_, _, _, polls, _ := f.snapshot()
	if polls < 2 || polls > 12 {
		t.Fatalf("polls = %d in 400 ms, want backoff (2..12)", polls)
	}
	if !strings.Contains(logBuf.String(), "401") {
		t.Fatalf("expected a clear log message about 401, got %q", logBuf.String())
	}
	if strings.Contains(logBuf.String(), "agt-1-secret") {
		t.Fatal("agent token leaked into the log")
	}
}

type syncBuffer struct {
	mu sync.Mutex
	b  strings.Builder
}

func (s *syncBuffer) Write(p []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.b.Write(p)
}

func (s *syncBuffer) String() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.b.String()
}

// ---------------------------------------------------------------- fake clock

type fakeClock struct {
	mu      sync.Mutex
	now     time.Time
	tickers []*fakeTicker
	timers  []*fakeTimer
}

type fakeTicker struct {
	period time.Duration
	next   time.Time
	ch     chan time.Time
	stop   chan struct{}
	once   sync.Once
}

func (t *fakeTicker) C() <-chan time.Time { return t.ch }
func (t *fakeTicker) Stop()               { t.once.Do(func() { close(t.stop) }) }

type fakeTimer struct {
	at time.Time
	ch chan time.Time
}

func newFakeClock() *fakeClock { return &fakeClock{now: time.Unix(1_000_000, 0)} }

func (c *fakeClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeClock) NewTicker(d time.Duration) Ticker {
	c.mu.Lock()
	defer c.mu.Unlock()
	// Unbuffered: Advance blocks until the loop has received the tick, so the
	// loop handles every tick and the test stays deterministic.
	t := &fakeTicker{period: d, next: c.now.Add(d), ch: make(chan time.Time), stop: make(chan struct{})}
	c.tickers = append(c.tickers, t)
	return t
}

func (c *fakeClock) After(d time.Duration) <-chan time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	t := &fakeTimer{at: c.now.Add(d), ch: make(chan time.Time, 1)}
	c.timers = append(c.timers, t)
	return t.ch
}

func (c *fakeClock) Advance(d time.Duration) {
	c.mu.Lock()
	c.now = c.now.Add(d)
	now := c.now
	var due []*fakeTicker
	for _, t := range c.tickers {
		if !t.next.After(now) {
			due = append(due, t)
			for !t.next.After(now) {
				t.next = t.next.Add(t.period)
			}
		}
	}
	var keep []*fakeTimer
	for _, t := range c.timers {
		if !t.at.After(now) {
			t.ch <- now
		} else {
			keep = append(keep, t)
		}
	}
	c.timers = keep
	c.mu.Unlock()
	for _, t := range due {
		select {
		case t.ch <- now:
		case <-t.stop:
		}
	}
}

func TestLoop_logFailingForever_stillReportsTerminalStatus(t *testing.T) {
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		logf("a line Helios cannot store")
		return runner.Success, nil
	}
	f := newFakeHelios(t, testJob(12, "env-a", goodSha))
	for i := 0; i < 1000; i++ {
		f.failLog = append(f.failLog, "500")
	}
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "SUCCESS despite a log Helios keeps failing on", hasStatus(f, "12:DEPLOYMENT_SUCCESS"))
}

func TestLoop_logFailingForAWhile_isStillDeliveredBeforeStatus(t *testing.T) {
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		logf("kept line")
		return runner.Success, nil
	}
	f := newFakeHelios(t, testJob(13, "env-a", goodSha))
	f.failLog = []string{"500", "503", "500"}
	start(t, testConfig(t), f, fastOptions(run))
	waitFor(t, "SUCCESS", hasStatus(f, "13:DEPLOYMENT_SUCCESS"))
	if !containsLine(f.allLogLines(13), "kept line") {
		t.Fatalf("log lost after a few 5xx: %q", f.allLogLines(13))
	}
}

func TestLoop_cancelForJobFinishedInHelios_stopsAndAccepts409(t *testing.T) {
	stopped := make(chan struct{})
	f := newFakeHelios(t, testJob(14, "env-a", goodSha))
	run := func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error) {
		// Helios already failed the job (silence timeout): it asks the agent to stop and
		// refuses the CANCELLED report with 409.
		f.cancelRequested.Store(true)
		logf("working")
		<-ctx.Done()
		close(stopped)
		return runner.Cancelled, ctx.Err()
	}
	f.failStatus = []string{"409"}
	start(t, testConfig(t), f, fastOptions(run))
	select {
	case <-stopped:
	case <-time.After(10 * time.Second):
		t.Fatal("playbook was not stopped")
	}
	waitFor(t, "polling again after the 409", func() bool {
		_, _, _, polls, attempts := f.snapshot()
		return attempts == 1 && polls >= 3
	})
}
