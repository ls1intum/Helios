// Package loop is the agent's main loop: poll Helios for a job, validate it
// against the allow-list, fetch the playbook repository named by the job,
// obtain a Vault token, run the playbook, stream its log, honour
// cancellation, revoke the token and report the terminal status. Jobs run
// strictly one after another and no polling happens while a job runs; the
// log, heartbeat and status calls are the agent's contact with Helios
// meanwhile.
package loop

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net/http"
	"regexp"
	"strings"
	"time"

	"helios-agent/internal/api"
	"helios-agent/internal/config"
	"helios-agent/internal/playbooks"
	"helios-agent/internal/runner"
	"helios-agent/internal/vault"
)

// Defaults for Options.
const (
	DefaultLogInterval = 2 * time.Second
	// DefaultHeartbeatInterval matches the default poll interval: a cancel
	// requested in Helios arrives with the answer to the next log request,
	// so even a quiet playbook learns of it within about 5 s.
	DefaultHeartbeatInterval = 5 * time.Second
	DefaultMinBackoff        = time.Second
	DefaultMaxBackoff        = time.Minute
	DefaultShutdownTimeout   = 5 * time.Second
)

// revokeTimeout bounds revoking the Vault token. Revoking uses its own
// context, so it also happens after a cancel, a timeout or on shutdown.
const revokeTimeout = 5 * time.Second

var shaPattern = regexp.MustCompile(`^[0-9a-f]{40}$`)

// Client is the part of api.Client the loop needs.
type Client interface {
	Poll(ctx context.Context) (*api.Job, error)
	PostStatus(ctx context.Context, jobID int64, status string) (bool, error)
	PostLog(ctx context.Context, jobID int64, lines []string, phase string) (bool, error)
}

// RunFunc runs one job; runner.Run in production.
type RunFunc func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error)

// SyncFunc clones or fetches repository below baseDir, checks out branch and
// returns the clone directory and its revision; playbooks.Sync in production.
type SyncFunc func(ctx context.Context, baseDir, repository, branch, tokenFile string) (dir, revision string, err error)

// Clock abstracts time so tests can drive the log and heartbeat schedule.
type Clock interface {
	Now() time.Time
	NewTicker(d time.Duration) Ticker
	After(d time.Duration) <-chan time.Time
}

// Ticker is the part of time.Ticker the loop needs.
type Ticker interface {
	C() <-chan time.Time
	Stop()
}

// Options tune the loop; zero values select the defaults.
type Options struct {
	Run               RunFunc
	SyncRepo          SyncFunc
	Clock             Clock
	LogInterval       time.Duration // how often buffered log lines are sent
	HeartbeatInterval time.Duration // empty log request after this much silence
	MinBackoff        time.Duration // first retry delay after a failed call
	MaxBackoff        time.Duration // retry delay cap
	MaxBufferBytes    int           // log lines kept while Helios is unreachable
	ShutdownTimeout   time.Duration // time to report a job interrupted by shutdown (at most half for the log)
	Logger            *log.Logger
}

func (o Options) withDefaults() Options {
	if o.Run == nil {
		o.Run = runner.Run
	}
	if o.SyncRepo == nil {
		o.SyncRepo = playbooks.Sync
	}
	if o.Clock == nil {
		o.Clock = realClock{}
	}
	if o.LogInterval <= 0 {
		o.LogInterval = DefaultLogInterval
	}
	if o.HeartbeatInterval <= 0 {
		o.HeartbeatInterval = DefaultHeartbeatInterval
	}
	if o.MinBackoff <= 0 {
		o.MinBackoff = DefaultMinBackoff
	}
	if o.MaxBackoff < o.MinBackoff {
		o.MaxBackoff = max(DefaultMaxBackoff, o.MinBackoff)
	}
	if o.MaxBufferBytes <= 0 {
		o.MaxBufferBytes = runner.DefaultBufferBytes
	}
	if o.ShutdownTimeout <= 0 {
		o.ShutdownTimeout = DefaultShutdownTimeout
	}
	if o.Logger == nil {
		o.Logger = log.Default()
	}
	return o
}

// Run runs the loop with default options until ctx is cancelled.
func Run(ctx context.Context, cfg config.Config, client Client) error {
	return RunWithOptions(ctx, cfg, client, Options{})
}

// RunWithOptions runs the loop until ctx is cancelled. It returns nil on
// cancellation; failures to reach Helios are retried, never returned.
func RunWithOptions(ctx context.Context, cfg config.Config, client Client, opts Options) error {
	l := &agentLoop{cfg: cfg, client: client, opts: opts.withDefaults()}
	return l.run(ctx)
}

type agentLoop struct {
	cfg    config.Config
	client Client
	opts   Options
}

func (l *agentLoop) logf(format string, args ...any) { l.opts.Logger.Printf(format, args...) }

func (l *agentLoop) sleep(ctx context.Context, d time.Duration) bool {
	select {
	case <-l.opts.Clock.After(d):
		return true
	case <-ctx.Done():
		return false
	}
}

func (l *agentLoop) nextBackoff(current time.Duration) time.Duration {
	if current <= 0 {
		return l.opts.MinBackoff
	}
	return min(current*2, l.opts.MaxBackoff)
}

func (l *agentLoop) run(ctx context.Context) error {
	var backoff time.Duration
	for ctx.Err() == nil {
		job, err := l.client.Poll(ctx)
		if err != nil {
			if ctx.Err() != nil {
				break
			}
			backoff = max(l.nextBackoff(backoff), min(l.cfg.PollInterval, l.opts.MaxBackoff))
			if api.IsStatus(err, http.StatusUnauthorized) {
				l.logf("poll rejected with HTTP 401: the agent is disabled in Helios or its token is invalid; "+
					"create a new agent and enroll again. Retrying in %v", backoff)
			} else {
				l.logf("poll failed: %v; retrying in %v", err, backoff)
			}
			l.sleep(ctx, backoff)
			continue
		}
		backoff = 0
		if job == nil {
			l.sleep(ctx, l.cfg.PollInterval)
			continue
		}
		l.handle(ctx, *job)
	}
	return nil
}

// handle validates and runs one claimed job and reports its outcome.
func (l *agentLoop) handle(ctx context.Context, job api.Job) {
	if job.JobID <= 0 {
		l.logf("ignoring job with invalid id %d", job.JobID)
		return
	}
	l.logf("job %d: claimed (environment %s, commit %s, requested by %s)",
		job.JobID, quote(job.EnvironmentName), quote(job.CommitSha), quote(job.RequestedBy))
	buf := runner.NewLogBuffer(l.opts.MaxBufferBytes)

	env, ok := l.cfg.Environments[job.EnvironmentName]
	if !ok {
		l.reject(ctx, job.JobID, buf, fmt.Sprintf("environment %s is not in this agent's allow-list", quote(job.EnvironmentName)))
		return
	}
	if !shaPattern.MatchString(job.CommitSha) {
		l.reject(ctx, job.JobID, buf, fmt.Sprintf("commit SHA %s is not 40 lowercase hexadecimal characters", quote(job.CommitSha)))
		return
	}

	if reason := checkPlaybookLocation(job, env); reason != "" {
		l.reject(ctx, job.JobID, buf, reason)
		return
	}

	buf.Add(fmt.Sprintf("[helios-agent] deploying commit %s to %s: playbook %s from %s (branch %s), inventory %s, group %s, timeout %v",
		job.CommitSha, job.EnvironmentName, job.PlaybookPath, env.Repository, job.PlaybookBranch, env.Inventory, env.InventoryGroup, env.Timeout))
	prep, err := l.prepare(ctx, job, env, buf)
	if err != nil {
		msg := err.Error() + "; nothing was executed"
		l.logf("job %d: %s", job.JobID, msg)
		buf.Add("[helios-agent] " + msg)
		buf.Add(fmt.Sprintf("[helios-agent] finished: %s", api.StatusFailed))
		l.finish(ctx, job.JobID, buf, api.StatusFailed, "")
		return
	}
	if status, stop := l.checkBeforeRun(ctx, job.JobID, buf); stop {
		prep.release()
		buf.Add(fmt.Sprintf("[helios-agent] finished: %s", status))
		l.finish(ctx, job.JobID, buf, status, "")
		return
	}
	status := l.execute(ctx, job, env, buf, prep)
	// PhaseRunning also here: a playbook that ends before the first log tick still had a DEPLOYMENT step.
	l.finish(ctx, job.JobID, buf, status, api.PhaseRunning)
}

// checkBeforeRun contacts Helios once more, still without a phase, right
// before the playbook starts: a cancel requested while the repository was
// fetched must not start Ansible. stop reports that the job ends here with
// status. If Helios is unreachable the playbook starts anyway; the log ticks
// during the run keep checking for a cancel.
func (l *agentLoop) checkBeforeRun(ctx context.Context, jobID int64, buf *runner.LogBuffer) (status string, stop bool) {
	_, cancel, err := l.sendLogs(ctx, jobID, buf, true, true, "")
	switch {
	case cancel:
		l.logf("job %d: cancel requested in Helios before the playbook started", jobID)
		buf.Add("[helios-agent] cancel requested in Helios before the playbook started; nothing was executed")
		return api.StatusCancelled, true
	case ctx.Err() != nil:
		buf.Add("[helios-agent] the agent is shutting down; nothing was executed")
		return api.StatusFailed, true
	case err != nil && !api.Retryable(err):
		l.logf("job %d: Helios rejected the log (%v); not starting the playbook", jobID, err)
		buf.Add("[helios-agent] Helios rejected the job before the playbook started; nothing was executed")
		return api.StatusFailed, true
	}
	return "", false
}

// checkPlaybookLocation validates the job's playbook location against the
// environment's configuration and returns why it is rejected, or "".
func checkPlaybookLocation(job api.Job, env config.EnvConfig) string {
	switch {
	case job.PlaybookRepository == "" && job.PlaybookBranch == "" && job.PlaybookPath == "":
		return "no Ansible playbook is set for this environment in Helios; set one in Setup Helios Runner or on the environment"
	case job.PlaybookRepository == "" || job.PlaybookBranch == "" || job.PlaybookPath == "":
		return fmt.Sprintf("the playbook location from Helios is incomplete (repository %s, branch %s, path %s)",
			quote(job.PlaybookRepository), quote(job.PlaybookBranch), quote(job.PlaybookPath))
	// ValidRepository first: EqualFold alone would also match non-ASCII look-alikes.
	case !config.ValidRepository(job.PlaybookRepository) || !strings.EqualFold(job.PlaybookRepository, env.Repository):
		return fmt.Sprintf("repository %s is not allowed for %s; this agent's config allows only %s",
			quote(job.PlaybookRepository), job.EnvironmentName, env.Repository)
	case !config.ValidBranch(job.PlaybookBranch):
		return fmt.Sprintf("branch %s is not a valid branch name", quote(job.PlaybookBranch))
	case !config.ValidPlaybookPath(job.PlaybookPath):
		return fmt.Sprintf("playbook path %s is not a relative .yml or .yaml path inside the repository", quote(job.PlaybookPath))
	}
	return ""
}

// prepared is the outcome of the prepare step.
type prepared struct {
	// repoDir is the clone; playbook is the absolute playbook path inside it.
	repoDir, playbook string
	// env is appended to the playbook's process environment (VAULT_ADDR and
	// VAULT_TOKEN, or nothing without a vault section). Never logged.
	env []string
	// release revokes the Vault token; it is safe to call when there is none.
	release func()
	// token is the Vault token ("" without one). Playbook output is redacted
	// with it before it enters the log buffer.
	token string
}

// prepare fetches the playbook repository, checks that the playbook is
// inside the clone and, if a vault section is configured, obtains a Vault
// token. An error names the failed step; it never contains a token.
func (l *agentLoop) prepare(ctx context.Context, job api.Job, env config.EnvConfig, buf *runner.LogBuffer) (prepared, error) {
	none := prepared{release: func() {}}
	// The configured name, not the job's spelling: one clone per repository.
	buf.Add(fmt.Sprintf("[helios-agent] fetching playbook repository %s (branch %s)", env.Repository, job.PlaybookBranch))
	dir, rev, err := l.opts.SyncRepo(ctx, l.cfg.RepositoriesDir, env.Repository, job.PlaybookBranch, env.GitHubTokenFile)
	if err != nil {
		return none, fmt.Errorf("fetching the playbook repository failed: %v", err)
	}
	buf.Add(fmt.Sprintf("[helios-agent] playbook repository %s at %s (branch %s)", env.Repository, rev, job.PlaybookBranch))
	l.logf("job %d: playbook repository %s at %s (branch %s)", job.JobID, env.Repository, rev, job.PlaybookBranch)
	playbook, err := playbooks.ResolvePlaybook(dir, job.PlaybookPath)
	if err != nil {
		return none, err
	}

	if l.cfg.Vault == nil {
		return prepared{repoDir: dir, playbook: playbook, release: func() {}}, nil
	}
	jobID := job.JobID
	vc := vault.Client{Address: l.cfg.Vault.Address, RoleIDFile: l.cfg.Vault.RoleIDFile, SecretIDFile: l.cfg.Vault.SecretIDFile}
	token, err := vc.Login(ctx)
	if err != nil {
		return none, fmt.Errorf("Vault login failed: %v", err)
	}
	buf.Add("[helios-agent] obtained a short-lived Vault token")
	revoked := false
	release := func() {
		if revoked {
			return
		}
		revoked = true
		rctx, cancel := context.WithTimeout(context.Background(), revokeTimeout)
		defer cancel()
		if err := vc.Revoke(rctx, token); err != nil {
			l.logf("job %d: revoking the Vault token failed: %v; it expires with its TTL", jobID, err)
			buf.Add(fmt.Sprintf("[helios-agent] revoking the Vault token failed: %v; it expires with its TTL", err))
			return
		}
		buf.Add("[helios-agent] Vault token revoked")
	}
	return prepared{repoDir: dir, playbook: playbook, env: []string{"VAULT_ADDR=" + vc.Address, "VAULT_TOKEN=" + token},
		release: release, token: token}, nil
}

func (l *agentLoop) reject(ctx context.Context, jobID int64, buf *runner.LogBuffer, reason string) {
	msg := "rejected: " + reason + "; nothing was executed"
	l.logf("job %d: %s", jobID, msg)
	buf.Add("[helios-agent] " + msg)
	l.finish(ctx, jobID, buf, api.StatusFailed, "")
}

// execute runs the playbook while sending log batches and heartbeats, and
// returns the terminal status to report.
func (l *agentLoop) execute(ctx context.Context, job api.Job, env config.EnvConfig, buf *runner.LogBuffer, prep prepared) string {
	// Revoke the token as soon as the run ends, whatever the outcome.
	defer prep.release()
	spec := runner.RunSpec{
		EnvironmentName: job.EnvironmentName,
		CommitSha:       job.CommitSha,
		RepoDir:         prep.repoDir,
		Playbook:        prep.playbook,
		Inventory:       env.Inventory,
		Environment:     env,
		Env:             prep.env,
	}

	runCtx, cancelRun := context.WithCancel(ctx)
	defer cancelRun()

	type outcome struct {
		res runner.Result
		err error
	}
	done := make(chan outcome, 1)
	ticker := l.opts.Clock.NewTicker(l.opts.LogInterval) // before the run starts, so no tick is missed
	defer ticker.Stop()
	lastSend := l.opts.Clock.Now()
	logf := buf.Add
	if prep.token != "" {
		// A playbook may echo its environment; the token must never reach Helios.
		logf = func(line string) { buf.Add(strings.ReplaceAll(line, prep.token, "[redacted]")) }
	}
	go func() {
		res, err := l.opts.Run(runCtx, spec, logf)
		done <- outcome{res, err}
	}()

	var (
		cancelRequested bool
		abandoned       bool // Helios answered 401/404: stop talking about this job
		nextAttempt     time.Time
		backoff         time.Duration
		out             outcome
	)
wait:
	for {
		select {
		case out = <-done:
			break wait
		case now := <-ticker.C():
			if abandoned || now.Before(nextAttempt) {
				continue
			}
			sent, cancel, err := l.sendLogs(ctx, job.JobID, buf, now.Sub(lastSend) >= l.opts.HeartbeatInterval, true, api.PhaseRunning)
			if sent {
				lastSend = now
			}
			switch {
			case err == nil:
				backoff = 0
				nextAttempt = time.Time{}
			case api.Retryable(err):
				backoff = l.nextBackoff(backoff)
				nextAttempt = now.Add(backoff)
				l.logf("job %d: sending log failed: %v; keeping it buffered, next attempt in %v", job.JobID, err, backoff)
			case ctx.Err() != nil:
				// shutting down; the run is being cancelled
			default:
				abandoned = true
				l.logf("job %d: Helios rejected the log (%v); stopping the playbook", job.JobID, err)
				cancelRun()
			}
			if cancel && !cancelRequested {
				cancelRequested = true
				l.logf("job %d: cancel requested in Helios; stopping the playbook", job.JobID)
				buf.Add("[helios-agent] cancel requested in Helios; stopping the playbook")
				cancelRun()
			}
		}
	}

	prep.release()

	var status string
	switch {
	case out.res == runner.Success:
		status = api.StatusSuccess
	case out.res == runner.Cancelled && cancelRequested:
		status = api.StatusCancelled
	case out.res == runner.Cancelled && ctx.Err() != nil:
		status = api.StatusFailed
		buf.Add("[helios-agent] the agent is shutting down; the playbook was stopped")
	case out.res == runner.Cancelled:
		status = api.StatusFailed
		buf.Add("[helios-agent] the playbook was stopped")
	default:
		status = api.StatusFailed
		if out.err != nil {
			buf.Add(fmt.Sprintf("[helios-agent] playbook failed: %v", out.err))
		}
	}
	buf.Add(fmt.Sprintf("[helios-agent] finished: %s", status))
	l.logf("job %d: run ended (%v), reporting %s", job.JobID, out.res, status)
	return status
}

// sendLogs sends all buffered lines in batches of at most 64 KiB, or an empty
// heartbeat when there is nothing to send and one is due. Retryable failures
// put the batch back. Batches Helios rejects as malformed or too large are
// dropped. It reports whether anything reached Helios and whether a cancel
// was requested. Every request carries phase (see api.PhaseRunning). With
// stopOnCancel it returns as soon as Helios requests a cancel, so the caller
// can stop the playbook before the rest of a backlog is sent; finish drains
// the remainder afterwards.
func (l *agentLoop) sendLogs(ctx context.Context, jobID int64, buf *runner.LogBuffer, heartbeat, stopOnCancel bool, phase string) (sent, cancel bool, err error) {
	for {
		batch := buf.Take(runner.MaxBatchBytes)
		if batch == nil {
			if sent || !heartbeat {
				return sent, cancel, nil
			}
			batch = []string{}
		}
		c, err := l.client.PostLog(ctx, jobID, batch, phase)
		switch {
		case err == nil:
			sent = true
			cancel = cancel || c
			if cancel && stopOnCancel {
				return sent, cancel, nil
			}
		case api.Retryable(err) || ctx.Err() != nil:
			buf.Requeue(batch)
			return sent, cancel, err
		case api.IsStatus(err, http.StatusRequestEntityTooLarge), api.IsStatus(err, http.StatusBadRequest):
			l.logf("job %d: Helios rejected %d log lines (%v); dropping them", jobID, len(batch), err)
			sent = true // Helios was reached
		default:
			return sent, cancel, err
		}
		if len(batch) == 0 {
			return sent, cancel, nil
		}
	}
}

// maxFinalLogFailures is how many times Helios may answer the remaining log
// with a server error before finish discards it to report the status.
const maxFinalLogFailures = 5

// finish sends the remaining log and then the terminal status, retrying
// network errors and 5xx with back-off until they are delivered. Logs must
// arrive first: Helios ignores log lines for a job that is no longer running.
// A log that Helios keeps answering with a server error is discarded after
// maxFinalLogFailures attempts, so it cannot hold back the status.
func (l *agentLoop) finish(ctx context.Context, jobID int64, buf *runner.LogBuffer, status, phase string) {
	if ctx.Err() != nil {
		l.finishOnShutdown(jobID, buf, status, phase)
		return
	}
	var (
		backoff     time.Duration
		logFailures int
	)
	for {
		_, _, err := l.sendLogs(ctx, jobID, buf, false, false, phase)
		var se *api.StatusError
		switch {
		case err == nil || ctx.Err() != nil:
		case !api.Retryable(err):
			l.logf("job %d: Helios rejected the log (%v); discarding the remaining log", jobID, err)
			discard(buf)
			err = nil
		case errors.As(err, &se):
			// Helios was reached but failed to store the log.
			if logFailures++; logFailures >= maxFinalLogFailures {
				n := discard(buf)
				l.logf("job %d: Helios failed to store the log %d times (%v); discarding %d remaining lines",
					jobID, logFailures, err, n)
				// One attempt to leave a trace in the job log; its outcome does not matter.
				_, _ = l.client.PostLog(ctx, jobID, []string{fmt.Sprintf(
					"[helios-agent] %d log lines were discarded because Helios failed to store them", n)}, phase)
				err = nil
			}
		}
		if err == nil {
			var done bool
			if done, err = l.postStatus(ctx, jobID, status); done {
				return
			}
		}
		if !api.Retryable(err) || ctx.Err() != nil {
			if ctx.Err() != nil {
				// Shut down while retrying: one last bounded attempt.
				l.finishOnShutdown(jobID, buf, status, phase)
				return
			}
			l.logf("job %d: giving up reporting %s: %v", jobID, status, err)
			return
		}
		backoff = l.nextBackoff(backoff)
		l.logf("job %d: Helios unreachable (%v); retrying to report %s in %v", jobID, err, status, backoff)
		if !l.sleep(ctx, backoff) {
			l.finishOnShutdown(jobID, buf, status, phase)
			return
		}
	}
}

// discard empties the buffer and returns how many lines it held.
func discard(buf *runner.LogBuffer) int {
	n := 0
	for batch := buf.Take(runner.MaxBatchBytes); batch != nil; batch = buf.Take(runner.MaxBatchBytes) {
		n += len(batch)
	}
	return n
}

// finishOnShutdown reports a job while the agent shuts down, within
// ShutdownTimeout so that Helios does not have to wait for the silence
// timeout. The remaining log gets at most half of the budget: the terminal
// status matters more and is attempted even if the log could not be sent.
func (l *agentLoop) finishOnShutdown(jobID int64, buf *runner.LogBuffer, status, phase string) {
	budget, cancel := context.WithTimeout(context.Background(), l.opts.ShutdownTimeout)
	defer cancel()

	logCtx, cancelLog := context.WithTimeout(budget, l.opts.ShutdownTimeout/2)
	_, _, err := l.sendLogs(logCtx, jobID, buf, false, false, phase)
	cancelLog()
	if err != nil {
		l.logf("job %d: shutting down; could not send the remaining log (%v)", jobID, err)
	}

	var backoff time.Duration
	for {
		done, err := l.postStatus(budget, jobID, status)
		if done {
			return
		}
		if !api.Retryable(err) || budget.Err() != nil {
			l.logf("job %d: shutting down before %s could be reported: %v", jobID, status, err)
			return
		}
		backoff = l.nextBackoff(backoff)
		if !l.sleep(budget, backoff) {
			l.logf("job %d: shutting down before %s could be reported", jobID, status)
			return
		}
	}
}

// postStatus sends the terminal status once. done is true when there is
// nothing more to do: delivered, or answered with a code that will not change
// on a retry (409, 404, 401).
func (l *agentLoop) postStatus(ctx context.Context, jobID int64, status string) (done bool, err error) {
	_, err = l.client.PostStatus(ctx, jobID, status)
	switch {
	case err == nil:
		l.logf("job %d: reported %s", jobID, status)
	case api.IsStatus(err, http.StatusConflict):
		l.logf("job %d: Helios already finalized the job with a different status (HTTP 409); not reporting %s", jobID, status)
	case api.IsStatus(err, http.StatusNotFound):
		l.logf("job %d: Helios says the job does not belong to this agent (HTTP 404); not reporting %s", jobID, status)
	case api.IsStatus(err, http.StatusUnauthorized):
		l.logf("job %d: status rejected with HTTP 401: the agent is disabled or its token is invalid", jobID)
	default:
		return false, err
	}
	return true, nil
}

// quote formats untrusted job fields for log lines: quoted, escaped and bounded.
func quote(s string) string {
	const maxRunes = 100
	r := []rune(s)
	if len(r) > maxRunes {
		return fmt.Sprintf("%q...", string(r[:maxRunes]))
	}
	return fmt.Sprintf("%q", s)
}

type realClock struct{}

func (realClock) Now() time.Time                         { return time.Now() }
func (realClock) After(d time.Duration) <-chan time.Time { return time.After(d) }
func (realClock) NewTicker(d time.Duration) Ticker       { return realTicker{time.NewTicker(d)} }

type realTicker struct{ t *time.Ticker }

func (t realTicker) C() <-chan time.Time { return t.t.C }
func (t realTicker) Stop()               { t.t.Stop() }
