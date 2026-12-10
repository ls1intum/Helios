// Package vault obtains a short-lived Vault token with an AppRole login and
// revokes it again. Only this package knows how the agent authenticates to
// Vault.
//
// Errors never contain the role_id, the secret_id or a token.
package vault

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"
)

// DefaultTimeout bounds one HTTP request to Vault when Client.Timeout is zero.
const DefaultTimeout = 30 * time.Second

// maxBody bounds how much of a Vault answer is read.
const maxBody = 1 << 20

// Client logs in with an AppRole whose role_id and secret_id are read from
// files on every Login, so a rotated secret_id takes effect without a restart.
type Client struct {
	Address      string // for example https://vault.example; a trailing slash is ignored
	RoleIDFile   string
	SecretIDFile string
	// Timeout overrides DefaultTimeout when positive.
	Timeout time.Duration
}

func (c Client) httpClient() *http.Client {
	timeout := c.Timeout
	if timeout <= 0 {
		timeout = DefaultTimeout
	}
	return &http.Client{Timeout: timeout, CheckRedirect: sameOriginRedirect}
}

// maxRedirects bounds the redirects followed within the configured origin.
const maxRedirects = 10

// sameOriginRedirect follows redirects only within the configured scheme and
// host: a redirect elsewhere would resend the secret_id body or the
// X-Vault-Token header to another server, or downgrade to http.
func sameOriginRedirect(req *http.Request, via []*http.Request) error {
	if len(via) >= maxRedirects {
		return fmt.Errorf("stopped after %d redirects", maxRedirects)
	}
	origin := via[0].URL
	if req.URL.Scheme != origin.Scheme || req.URL.Host != origin.Host {
		return errors.New("refusing a redirect to another scheme or host")
	}
	return nil
}

func (c Client) url(path string) string {
	return strings.TrimRight(c.Address, "/") + path
}

// Login performs POST /v1/auth/approle/login and returns auth.client_token.
func (c Client) Login(ctx context.Context) (string, error) {
	roleID, err := readCredential(c.RoleIDFile, "role_id")
	if err != nil {
		return "", err
	}
	secretID, err := readCredential(c.SecretIDFile, "secret_id")
	if err != nil {
		return "", err
	}
	body, err := json.Marshal(map[string]string{"role_id": roleID, "secret_id": secretID})
	if err != nil {
		return "", fmt.Errorf("vault login: encode request: %w", err)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.url("/v1/auth/approle/login"), bytes.NewReader(body))
	if err != nil {
		return "", fmt.Errorf("vault login: invalid address %q", c.Address)
	}
	req.Header.Set("Content-Type", "application/json")
	// Transport errors name the URL (without any password), never the body
	// or headers, which are the only places credentials and tokens travel.
	resp, err := c.httpClient().Do(req)
	if err != nil {
		return "", fmt.Errorf("vault login: %w", err)
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxBody))
	if err != nil {
		return "", fmt.Errorf("vault login: read answer: %w", err)
	}
	if resp.StatusCode/100 != 2 {
		return "", fmt.Errorf("vault login: HTTP %d%s", resp.StatusCode, vaultErrors(raw, roleID, secretID))
	}
	var answer struct {
		Auth *struct {
			ClientToken string `json:"client_token"`
		} `json:"auth"`
	}
	if err := json.Unmarshal(raw, &answer); err != nil {
		return "", errors.New("vault login: answer is not valid JSON")
	}
	if answer.Auth == nil || strings.TrimSpace(answer.Auth.ClientToken) == "" {
		return "", errors.New("vault login: answer contains no auth.client_token")
	}
	return answer.Auth.ClientToken, nil
}

// Revoke performs POST /v1/auth/token/revoke-self with the token.
func (c Client) Revoke(ctx context.Context, token string) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.url("/v1/auth/token/revoke-self"), nil)
	if err != nil {
		return fmt.Errorf("vault revoke: invalid address %q", c.Address)
	}
	req.Header.Set("X-Vault-Token", token)
	resp, err := c.httpClient().Do(req)
	if err != nil {
		return fmt.Errorf("vault revoke: %w", err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(resp.Body, maxBody))
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("vault revoke: HTTP %d%s", resp.StatusCode, vaultErrors(raw, token))
	}
	return nil
}

func readCredential(path, name string) (string, error) {
	if path == "" {
		return "", fmt.Errorf("vault login: no %s file configured", name)
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		// The *PathError names the file and the reason, never the content.
		return "", fmt.Errorf("vault login: read %s file: %w", name, err)
	}
	v := strings.TrimSpace(string(raw))
	if v == "" {
		return "", fmt.Errorf("vault login: %s file %s is empty", name, path)
	}
	return v, nil
}

// vaultErrors formats Vault's "errors" array for an error message, with every
// secret replaced. It returns "" if the answer has none.
func vaultErrors(raw []byte, secrets ...string) string {
	var answer struct {
		Errors []string `json:"errors"`
	}
	if json.Unmarshal(raw, &answer) != nil || len(answer.Errors) == 0 {
		return ""
	}
	msg := strings.Join(answer.Errors, "; ")
	for _, s := range secrets {
		if s != "" {
			msg = strings.ReplaceAll(msg, s, "[redacted]")
		}
	}
	const maxLen = 300
	if len(msg) > maxLen {
		msg = msg[:maxLen] + "..."
	}
	return ": " + msg
}
