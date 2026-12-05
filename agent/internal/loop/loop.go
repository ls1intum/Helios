// Package loop is the agent's main loop: poll Helios for a job, validate it
// against the allow-list, run it, stream its log, honour cancellation and
// report the terminal status. Jobs run strictly one after another and no
// polling happens while a job runs; the log, heartbeat and status calls are
// the agent's contact with Helios meanwhile.
package loop

import (
	"context"
	"fmt"
	"log"
	"net/http"
	"regexp"
	"time"

	"helios-agent/internal/api"
	"helios-agent/internal/config"
	"helios-agent/internal/runner"
)

// Defaults for Options.
const (
	DefaultLogInterval       = 2 * time.Second
	DefaultHeartbeatInterval = 30 * time.Second
	DefaultMinBackoff        = time.Second
	DefaultMaxBackoff        = time.Minute
	DefaultShutdownTimeout   = 5 * time.Second
)

var shaPattern = regexp.MustCompile(`^[0-9a-f]{40}$`)

// Client is the part of api.Client the loop needs.
type Client interface {
	Poll(ctx context.Context) (*api.Job, error)
	PostStatus(ctx context.Context, jobID int64, status string) (bool, error)
	PostLog(ctx context.Context, jobID int64, lines []string) (bool, error)
}

// RunFunc runs one job; runner.Run in production.
type RunFunc func(ctx context.Context, spec runner.RunSpec, logf func(string)) (runner.Result, error)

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
	Clock             Clock
	LogInterval       time.Duration // how often buffered log lines are sent
	HeartbeatInterval time.Duration // empty log request after this much silence
	MinBackoff        time.Duration // first retry delay after a failed call
	MaxBackoff        time.Duration // retry delay cap
	MaxBufferBytes    int           // log lines kept while Helios is unreachable
	ShutdownTimeout   time.Duration // time to report a job interrupted by shutdown
	Logger            *log.Logger
}

func (o Options) withDefaults() Options {
	if o.Run == nil {
		o.Run = runner.Run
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

	status := l.execute(ctx, job, env, buf)
	l.finish(ctx, job.JobID, buf, status)
}

func (l *agentLoop) reject(ctx context.Context, jobID int64, buf *runner.LogBuffer, reason string) {
	msg := "rejected: " + reason + "; nothing was executed"
	l.logf("job %d: %s", jobID, msg)
	buf.Add("[helios-agent] " + msg)
	l.finish(ctx, jobID, buf, api.StatusFailed)
}

// execute runs the playbook while sending log batches and heartbeats, and
// returns the terminal status to report.
func (l *agentLoop) execute(ctx context.Context, job api.Job, env config.EnvConfig, buf *runner.LogBuffer) string {
	spec := runner.RunSpec{
		EnvironmentName: job.EnvironmentName,
		CommitSha:       job.CommitSha,
		RepoDir:         l.cfg.DeploymentRepository.Dir,
		Inventory:       l.cfg.AnsibleInventory,
		Environment:     env,
	}
	buf.Add(fmt.Sprintf("[helios-agent] deploying commit %s to %s: playbook %s, inventory %s, group %s, timeout %v",
		job.CommitSha, job.EnvironmentName, env.Playbook, l.cfg.AnsibleInventory, env.InventoryGroup, env.Timeout))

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
	go func() {
		res, err := l.opts.Run(runCtx, spec, buf.Add)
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
			sent, cancel, err := l.sendLogs(ctx, job.JobID, buf, now.Sub(lastSend) >= l.opts.HeartbeatInterval)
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
// was requested.
func (l *agentLoop) sendLogs(ctx context.Context, jobID int64, buf *runner.LogBuffer, heartbeat bool) (sent, cancel bool, err error) {
	for {
		batch := buf.Take(runner.MaxBatchBytes)
		if batch == nil {
			if sent || !heartbeat {
				return sent, cancel, nil
			}
			batch = []string{}
		}
		c, err := l.client.PostLog(ctx, jobID, batch)
		switch {
		case err == nil:
			sent = true
			cancel = cancel || c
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

// finish sends the remaining log and then the terminal status, retrying
// network errors and 5xx with back-off until they are delivered. Logs must
// arrive first: Helios ignores log lines for a job that is no longer running.
func (l *agentLoop) finish(ctx context.Context, jobID int64, buf *runner.LogBuffer, status string) {
	sendCtx := ctx
	if ctx.Err() != nil {
		// Shutting down: one bounded attempt so Helios does not have to wait
		// for the silence timeout.
		var cancel context.CancelFunc
		sendCtx, cancel = context.WithTimeout(context.Background(), l.opts.ShutdownTimeout)
		defer cancel()
	}
	var backoff time.Duration
	for {
		_, _, err := l.sendLogs(sendCtx, jobID, buf, false)
		if err != nil && !api.Retryable(err) && sendCtx.Err() == nil {
			l.logf("job %d: Helios rejected the log (%v); discarding the remaining log", jobID, err)
			for buf.Take(runner.MaxBatchBytes) != nil {
			}
			err = nil
		}
		if err == nil {
			_, err = l.client.PostStatus(sendCtx, jobID, status)
			switch {
			case err == nil:
				l.logf("job %d: reported %s", jobID, status)
				return
			case api.IsStatus(err, http.StatusConflict):
				l.logf("job %d: Helios already finalized the job with a different status (HTTP 409); not reporting %s", jobID, status)
				return
			case api.IsStatus(err, http.StatusNotFound):
				l.logf("job %d: Helios says the job does not belong to this agent (HTTP 404); not reporting %s", jobID, status)
				return
			case api.IsStatus(err, http.StatusUnauthorized):
				l.logf("job %d: status rejected with HTTP 401: the agent is disabled or its token is invalid", jobID)
				return
			}
		}
		if !api.Retryable(err) || sendCtx.Err() != nil {
			l.logf("job %d: giving up reporting %s: %v", jobID, status, err)
			return
		}
		backoff = l.nextBackoff(backoff)
		l.logf("job %d: Helios unreachable (%v); retrying to report %s in %v", jobID, err, status, backoff)
		if !l.sleep(sendCtx, backoff) {
			l.logf("job %d: shutting down before %s could be reported", jobID, status)
			return
		}
	}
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
