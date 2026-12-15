// Package api is the HTTP client for the Helios agent API (/api/agent/**).
package api

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Terminal job statuses accepted by POST /api/agent/jobs/{id}/status.
const (
	StatusSuccess   = "DEPLOYMENT_SUCCESS"
	StatusFailed    = "FAILED"
	StatusCancelled = "CANCELLED"
)

// PhaseRunning tells Helios on POST /api/agent/jobs/{id}/log that the
// playbook is running, which starts the DEPLOYMENT step in Helios. Requests
// without a phase leave the job in PRE-DEPLOYMENT.
const PhaseRunning = "RUNNING"

// maxResponseBytes bounds how much of a response body is read.
const maxResponseBytes = 1 << 20

// Job is a deployment claimed by POST /api/agent/poll. All fields are
// untrusted input and must be validated before use.
type Job struct {
	JobID           int64  `json:"jobId"`
	EnvironmentName string `json:"environmentName"`
	CommitSha       string `json:"commitSha"`
	RequestedBy     string `json:"requestedBy"`
	// The playbook location Helios resolved when the deployment was
	// requested; all three are empty (null in JSON) when none was set.
	PlaybookRepository string `json:"playbookRepository"`
	PlaybookBranch     string `json:"playbookBranch"`
	PlaybookPath       string `json:"playbookPath"`
}

// StatusError is returned for any non-2xx answer.
type StatusError struct {
	Method string
	Path   string
	Code   int
}

func (e *StatusError) Error() string {
	return fmt.Sprintf("%s %s: HTTP %d %s", e.Method, e.Path, e.Code, http.StatusText(e.Code))
}

// IsStatus reports whether err is a StatusError with the given HTTP code.
func IsStatus(err error, code int) bool {
	var se *StatusError
	return errors.As(err, &se) && se.Code == code
}

// Retryable reports whether a failed call should be retried later: network
// errors, 5xx and 429. Client errors (4xx) and context cancellation are final.
func Retryable(err error) bool {
	if err == nil || errors.Is(err, context.Canceled) {
		return false
	}
	var se *StatusError
	if errors.As(err, &se) {
		return se.Code >= 500 || se.Code == http.StatusTooManyRequests
	}
	return true
}

// Client talks to one Helios instance. It is safe for concurrent use.
type Client struct {
	baseURL string
	http    *http.Client

	mu    sync.RWMutex
	token string
}

// New returns a client for baseURL (for example https://helios.example) that
// authenticates with token. A nil httpClient uses a client with a 30 s timeout.
func New(baseURL, token string, httpClient *http.Client) *Client {
	if httpClient == nil {
		httpClient = &http.Client{Timeout: 30 * time.Second}
	}
	return &Client{baseURL: strings.TrimRight(baseURL, "/"), http: httpClient, token: token}
}

// Register exchanges a one-time enrollment token for the agent token. On
// success the client uses the new token for all further calls.
func (c *Client) Register(ctx context.Context, enrollmentToken string) (string, error) {
	var resp struct {
		AgentToken string `json:"agentToken"`
		AgentName  string `json:"agentName"`
	}
	ok, err := c.do(ctx, "/api/agent/register", map[string]string{"enrollmentToken": enrollmentToken}, false, &resp)
	if err != nil {
		return "", err
	}
	if !ok || resp.AgentToken == "" {
		return "", errors.New("register: response contains no agent token")
	}
	c.mu.Lock()
	c.token = resp.AgentToken
	c.mu.Unlock()
	return resp.AgentToken, nil
}

// Poll claims the next job. It returns a nil job when there is none (204).
func (c *Client) Poll(ctx context.Context) (*Job, error) {
	var job Job
	ok, err := c.do(ctx, "/api/agent/poll", nil, true, &job)
	if err != nil || !ok {
		return nil, err
	}
	return &job, nil
}

// PostStatus reports a terminal status and returns whether a cancel was requested.
func (c *Client) PostStatus(ctx context.Context, jobID int64, status string) (bool, error) {
	var resp struct {
		CancelRequested bool `json:"cancelRequested"`
	}
	_, err := c.do(ctx, jobPath(jobID, "status"), map[string]string{"status": status}, true, &resp)
	return resp.CancelRequested, err
}

// logRequest is the body of POST /api/agent/jobs/{id}/log.
type logRequest struct {
	Lines []string `json:"lines"`
	Phase string   `json:"phase,omitempty"`
}

// PostLog appends lines to the job log; an empty slice is a heartbeat. phase
// is PhaseRunning or "" (still preparing). It returns whether a cancel was
// requested.
func (c *Client) PostLog(ctx context.Context, jobID int64, lines []string, phase string) (bool, error) {
	if lines == nil {
		lines = []string{}
	}
	var resp struct {
		CancelRequested bool `json:"cancelRequested"`
	}
	_, err := c.do(ctx, jobPath(jobID, "log"), logRequest{Lines: lines, Phase: phase}, true, &resp)
	return resp.CancelRequested, err
}

func jobPath(jobID int64, action string) string {
	return "/api/agent/jobs/" + strconv.FormatInt(jobID, 10) + "/" + action
}

// do POSTs body as JSON and decodes a JSON answer into out. It returns false
// without error for 204. Errors never contain request bodies or tokens.
func (c *Client) do(ctx context.Context, path string, body any, auth bool, out any) (bool, error) {
	var reader io.Reader = http.NoBody
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			return false, err
		}
		reader = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.baseURL+path, reader)
	if err != nil {
		return false, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	req.Header.Set("Accept", "application/json")
	if auth {
		c.mu.RLock()
		token := c.token
		c.mu.RUnlock()
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return false, fmt.Errorf("POST %s: %w", path, err)
	}
	defer func() {
		io.Copy(io.Discard, io.LimitReader(resp.Body, maxResponseBytes))
		resp.Body.Close()
	}()
	if resp.StatusCode == http.StatusNoContent {
		return false, nil
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return false, &StatusError{Method: http.MethodPost, Path: path, Code: resp.StatusCode}
	}
	if out != nil {
		if err := json.NewDecoder(io.LimitReader(resp.Body, maxResponseBytes)).Decode(out); err != nil {
			return false, fmt.Errorf("POST %s: decode response: %w", path, err)
		}
	}
	return true, nil
}
