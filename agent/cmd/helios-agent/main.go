// Command helios-agent runs Helios deployment jobs inside a private network.
//
// Usage: helios-agent -config /etc/helios-agent/config.yaml
//
// With -check-config it only loads and validates the configuration and exits
// with 0 (valid) or 1 (invalid); the setup scripts use this before they
// install a changed config.yaml.
//
// On the first start HELIOS_ENROLLMENT_TOKEN must hold the one-time
// enrollment token; the agent registers, stores its own token in token_file
// (mode 0600) and ignores the variable on later starts.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"log"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"helios-agent/internal/api"
	"helios-agent/internal/config"
	"helios-agent/internal/loop"
)

// version is set at build time with -ldflags "-X main.version=...".
var version = "dev"

const enrollmentEnv = "HELIOS_ENROLLMENT_TOKEN"

func main() {
	os.Exit(runMain(os.Args[1:], os.Stderr))
}

func runMain(args []string, stderr io.Writer) int {
	logger := log.New(stderr, "", log.LstdFlags)
	flags := flag.NewFlagSet("helios-agent", flag.ContinueOnError)
	flags.SetOutput(stderr)
	configPath := flags.String("config", "", "path to config.yaml (required)")
	showVersion := flags.Bool("version", false, "print the version and exit")
	checkConfig := flags.Bool("check-config", false, "validate the configuration, then exit with 0 (valid) or 1 (invalid)")
	if err := flags.Parse(args); err != nil {
		return 2
	}
	if *showVersion {
		fmt.Fprintln(stderr, "helios-agent", version)
		return 0
	}
	if *configPath == "" {
		fmt.Fprintln(stderr, "usage: helios-agent -config <path> [-check-config]")
		return 2
	}

	cfg, err := config.Load(*configPath)
	if err != nil {
		if *checkConfig {
			fmt.Fprintf(stderr, "configuration error: %v\n", err)
		} else {
			logger.Printf("configuration error: %v", err)
		}
		return 1
	}
	if *checkConfig {
		fmt.Fprintf(stderr, "configuration %s is valid: %d allow-listed environment(s)\n", *configPath, len(cfg.Environments))
		return 0
	}

	// Read the enrollment token once and remove it from the environment so
	// that it is never passed on to ansible-playbook.
	enrollmentToken := strings.TrimSpace(os.Getenv(enrollmentEnv))
	os.Unsetenv(enrollmentEnv)

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	vaultInfo := "no Vault token (no vault section)"
	if cfg.Vault != nil {
		vaultInfo = "Vault token per job from " + cfg.Vault.Address
	}
	logger.Printf("helios-agent %s starting: Helios %s, %d allow-listed environment(s), repositories in %s, %s",
		version, cfg.HeliosURL, len(cfg.Environments), cfg.RepositoriesDir, vaultInfo)
	if len(cfg.Environments) == 0 {
		logger.Printf("warning: no environment is allow-listed; every job is rejected until one is added to %s", *configPath)
	}

	client := api.New(cfg.HeliosURL, "", nil)
	token, err := obtainToken(ctx, client, cfg.TokenFile, enrollmentToken, logger)
	if err != nil {
		if ctx.Err() != nil {
			return 0
		}
		logger.Printf("startup error: %v", err)
		return 1
	}
	client = api.New(cfg.HeliosURL, token, nil)

	if err := loop.Run(ctx, cfg, client); err != nil {
		logger.Printf("agent stopped: %v", err)
		return 1
	}
	logger.Printf("helios-agent stopped")
	return 0
}

// obtainToken returns the agent token from tokenFile or, if the file does not
// exist yet, registers with enrollmentToken and writes the file with mode
// 0600. Tokens are never logged.
func obtainToken(ctx context.Context, client *api.Client, tokenFile, enrollmentToken string, logger *log.Logger) (string, error) {
	raw, err := os.ReadFile(tokenFile)
	switch {
	case err == nil:
		token := strings.TrimSpace(string(raw))
		if token == "" {
			return "", fmt.Errorf("token file %s is empty; delete it and enroll again with %s", tokenFile, enrollmentEnv)
		}
		if info, statErr := os.Stat(tokenFile); statErr == nil && info.Mode().Perm()&0o077 != 0 {
			logger.Printf("warning: token file %s has mode %v; it should be 0600", tokenFile, info.Mode().Perm())
		}
		if enrollmentToken != "" {
			logger.Printf("token file %s exists; ignoring %s (remove it from the service configuration)", tokenFile, enrollmentEnv)
		}
		return token, nil
	case !errors.Is(err, fs.ErrNotExist):
		return "", fmt.Errorf("read token file: %w", err)
	}

	if enrollmentToken == "" {
		return "", fmt.Errorf("token file %s does not exist and %s is not set; set it to the enrollment token for the first start", tokenFile, enrollmentEnv)
	}

	logger.Printf("no token file yet; registering with Helios using the enrollment token")
	backoff := time.Second
	var token string
	for {
		token, err = client.Register(ctx, enrollmentToken)
		if err == nil {
			break
		}
		if !api.Retryable(err) || ctx.Err() != nil {
			return "", fmt.Errorf("registration failed (the enrollment token is unknown or was already used if this is HTTP 401): %w", err)
		}
		logger.Printf("registration failed: %v; retrying in %v", err, backoff)
		select {
		case <-time.After(backoff):
		case <-ctx.Done():
			return "", ctx.Err()
		}
		backoff = min(backoff*2, time.Minute)
	}
	if err := writeTokenFile(tokenFile, token); err != nil {
		return "", fmt.Errorf("registered, but could not store the token (enroll again with a new agent): %w", err)
	}
	logger.Printf("registered; token stored in %s", tokenFile)
	return token, nil
}

// writeTokenFile writes token atomically with mode 0600, creating the parent
// directory with mode 0700 if needed.
func writeTokenFile(path, token string) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".token-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name()) // no-op after the rename
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.WriteString(token + "\n"); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), path)
}
