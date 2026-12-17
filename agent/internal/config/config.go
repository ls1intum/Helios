// Package config loads and validates the agent's config.yaml.
//
// The environments map is the agent's allow-list: a job is only ever run for
// an environment name that is a key of it, from the repository, with the
// inventory, inventory group and timeout configured here. Which playbook of
// that repository runs is part of the job. Everything path-like stays inside
// the clone of the repository.
package config

import (
	"bytes"
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
	"unicode"

	"gopkg.in/yaml.v3"
)

// DefaultPollInterval is used when poll_interval is not set.
const DefaultPollInterval = 5 * time.Second

// DefaultRepositoriesDir is used when neither repositories_dir nor token_file
// is set; otherwise the default is "repositories" next to the token file, so a
// per-project runner clones into its own state directory.
const DefaultRepositoriesDir = "/var/lib/helios-agent/repositories"

// The playbook location syntax, the same on the Helios server.
var (
	repositoryPattern = regexp.MustCompile(`^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`)
	branchPattern     = regexp.MustCompile(`^[A-Za-z0-9._/-]+$`)
	playbookPattern   = regexp.MustCompile(`^[A-Za-z0-9._/-]+\.ya?ml$`)
)

// ValidRepository reports whether r is an "owner/name" GitHub repository.
// As on the server, "." and ".." are rejected as owner or name: the
// clone lives in <repositories_dir>/<owner>/<name>.
func ValidRepository(r string) bool {
	if !repositoryPattern.MatchString(r) {
		return false
	}
	for _, part := range strings.Split(r, "/") {
		if part == "." || part == ".." {
			return false
		}
	}
	return true
}

// ValidBranch reports whether b is a branch name git cannot mistake for an
// option or a range.
func ValidBranch(b string) bool {
	return branchPattern.MatchString(b) && !strings.Contains(b, "..") &&
		!strings.HasPrefix(b, "-") && !strings.HasPrefix(b, "/")
}

// ValidPlaybookPath reports whether p is a relative .yml or .yaml path
// without a ".." segment.
func ValidPlaybookPath(p string) bool {
	if !playbookPattern.MatchString(p) || strings.HasPrefix(p, "/") || strings.HasPrefix(p, "-") {
		return false
	}
	for _, part := range strings.Split(p, "/") {
		if part == ".." {
			return false
		}
	}
	return true
}

// Config is the validated agent configuration.
type Config struct {
	HeliosURL    string
	TokenFile    string
	PollInterval time.Duration
	// RepositoriesDir is absolute after Load; each repository is cloned into
	// <RepositoriesDir>/<owner>/<name>.
	RepositoriesDir string
	// Environments is the allow-list, keyed by the exact Helios environment
	// name. It may be empty; every job is then rejected.
	Environments map[string]EnvConfig
	// Vault is nil when the config has no vault section; jobs then run
	// without a Vault token.
	Vault *Vault
}

// Vault is the AppRole login used to obtain a short-lived token per job.
type Vault struct {
	Address      string
	RoleIDFile   string
	SecretIDFile string
}

// EnvConfig describes how one allow-listed environment is deployed.
type EnvConfig struct {
	// Repository is the only "owner/name" whose playbooks may run for this
	// environment, lower-cased.
	Repository string
	// Inventory is relative to the clone of Repository.
	Inventory      string
	InventoryGroup string
	Timeout        time.Duration
	// GitHubTokenFile is the absolute path of a file holding a token with
	// read access to Repository, or "" for a public repository.
	GitHubTokenFile string
}

type fileConfig struct {
	HeliosURL       string                   `yaml:"helios_url"`
	TokenFile       string                   `yaml:"token_file"`
	PollInterval    time.Duration            `yaml:"poll_interval"`
	RepositoriesDir string                   `yaml:"repositories_dir"`
	Vault           *fileVault               `yaml:"vault"`
	Environments    map[string]fileEnvConfig `yaml:"environments"`

	// vaultKeyPresent is true when the document has a top-level vault key,
	// even with an empty value (which leaves Vault nil).
	vaultKeyPresent bool
}

type fileVault struct {
	Address      string `yaml:"address"`
	RoleIDFile   string `yaml:"role_id_file"`
	SecretIDFile string `yaml:"secret_id_file"`
}

type fileEnvConfig struct {
	Repository      string        `yaml:"repository"`
	GitHubTokenFile string        `yaml:"github_token_file"`
	Inventory       string        `yaml:"inventory"`
	InventoryGroup  string        `yaml:"inventory_group"`
	Timeout         time.Duration `yaml:"timeout"`
}

// checkOldFormat explains the keys of the previous format, which strict
// decoding would only report as unknown.
func checkOldFormat(keys map[string]any) error {
	var errs []error
	if _, ok := keys["deployment_repository"]; ok {
		errs = append(errs, errors.New("deployment_repository was replaced by repositories_dir and per-environment repository"))
	}
	if _, ok := keys["ansible_inventory"]; ok {
		errs = append(errs, errors.New("ansible_inventory was replaced by per-environment inventory"))
	}
	if envs, ok := keys["environments"].(map[string]any); ok {
		names := make([]string, 0, len(envs))
		for name := range envs {
			names = append(names, name)
		}
		sort.Strings(names)
		for _, name := range names {
			if env, ok := envs[name].(map[string]any); ok {
				if _, ok := env["playbook"]; ok {
					errs = append(errs, fmt.Errorf("environments[%q].playbook is no longer configured on the agent; "+
						"set the playbook location in Helios", name))
				}
			}
		}
	}
	return errors.Join(errs...)
}

// Load reads and validates the configuration file at path.
func Load(path string) (Config, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return Config{}, fmt.Errorf("read config: %w", err)
	}
	var keys map[string]any
	if err := yaml.Unmarshal(raw, &keys); err == nil {
		if err := checkOldFormat(keys); err != nil {
			return Config{}, fmt.Errorf("invalid config %s: %w", path, err)
		}
	}
	var fc fileConfig
	dec := yaml.NewDecoder(bytes.NewReader(raw))
	dec.KnownFields(true) // reject unknown and misspelled keys
	if err := dec.Decode(&fc); err != nil {
		return Config{}, fmt.Errorf("parse config %s: %w", path, err)
	}
	_, fc.vaultKeyPresent = keys["vault"]
	cfg, err := fc.validate()
	if err != nil {
		return Config{}, fmt.Errorf("invalid config %s: %w", path, err)
	}
	return cfg, nil
}

func (fc fileConfig) validate() (Config, error) {
	var errs []error
	fail := func(format string, args ...any) { errs = append(errs, fmt.Errorf(format, args...)) }

	cfg := Config{
		HeliosURL:       strings.TrimSpace(fc.HeliosURL),
		TokenFile:       fc.TokenFile,
		PollInterval:    fc.PollInterval,
		RepositoriesDir: fc.RepositoriesDir,
		Environments:    make(map[string]EnvConfig, len(fc.Environments)),
	}

	if cfg.HeliosURL == "" {
		fail("helios_url is required")
	} else if !isSecureURL(cfg.HeliosURL) {
		fail("helios_url must be an https URL (http only for localhost), got %q", cfg.HeliosURL)
	}
	if cfg.TokenFile == "" {
		fail("token_file is required")
	}
	switch {
	case cfg.PollInterval == 0:
		cfg.PollInterval = DefaultPollInterval
	case cfg.PollInterval < 0:
		fail("poll_interval must be positive, got %v", cfg.PollInterval)
	}

	if cfg.RepositoriesDir == "" {
		cfg.RepositoriesDir = DefaultRepositoriesDir
		if cfg.TokenFile != "" {
			cfg.RepositoriesDir = filepath.Join(filepath.Dir(cfg.TokenFile), "repositories")
		}
	}
	if abs, err := filepath.Abs(cfg.RepositoriesDir); err != nil {
		fail("repositories_dir: %v", err)
	} else {
		cfg.RepositoriesDir = abs
	}

	switch {
	case fc.Vault != nil:
		v := Vault{
			Address:      strings.TrimRight(strings.TrimSpace(fc.Vault.Address), "/"),
			RoleIDFile:   strings.TrimSpace(fc.Vault.RoleIDFile),
			SecretIDFile: strings.TrimSpace(fc.Vault.SecretIDFile),
		}
		if v.Address == "" {
			fail("vault.address is required in the vault section")
		} else if !isSecureURL(v.Address) {
			fail("vault.address must be an https URL (http only for localhost), got %q", v.Address)
		}
		if v.RoleIDFile == "" {
			fail("vault.role_id_file is required in the vault section")
		}
		if v.SecretIDFile == "" {
			fail("vault.secret_id_file is required in the vault section")
		}
		cfg.Vault = &v
	case fc.vaultKeyPresent:
		fail("vault section is empty; set vault.address, vault.role_id_file and vault.secret_id_file or remove it")
	}

	// An empty allow-list is valid: the agent then registers and polls, but
	// rejects every job. helios-runner-add-project starts a runner this way
	// before its first environment is added.
	names := make([]string, 0, len(fc.Environments))
	for name := range fc.Environments {
		names = append(names, name)
	}
	sort.Strings(names) // deterministic error order
	for _, name := range names {
		env := fc.Environments[name]
		if err := checkEnvironmentName(name); err != nil {
			fail("environment name %q %v", name, err)
		}
		repository := strings.ToLower(strings.TrimSpace(env.Repository))
		if repository == "" {
			fail("environments[%q].repository is required", name)
		} else if !ValidRepository(repository) {
			fail("environments[%q].repository must be a GitHub repository \"owner/name\", got %q", name, env.Repository)
		}
		if env.GitHubTokenFile != "" && !filepath.IsAbs(env.GitHubTokenFile) {
			fail("environments[%q].github_token_file must be an absolute path, got %q", name, env.GitHubTokenFile)
		}
		if err := checkInsideRepo(env.Inventory); err != nil {
			fail("environments[%q].inventory %v", name, err)
		}
		if strings.TrimSpace(env.InventoryGroup) == "" {
			fail("environments[%q].inventory_group is required", name)
		}
		if env.Timeout <= 0 {
			fail("environments[%q].timeout must be positive, got %v", name, env.Timeout)
		}
		cfg.Environments[name] = EnvConfig{
			Repository:      repository,
			Inventory:       env.Inventory,
			InventoryGroup:  env.InventoryGroup,
			Timeout:         env.Timeout,
			GitHubTokenFile: env.GitHubTokenFile,
		}
	}

	if len(errs) > 0 {
		return Config{}, errors.Join(errs...)
	}
	return cfg, nil
}

// isSecureURL accepts https URLs, and http URLs whose host is a loopback
// address or localhost: the agent token, the AppRole secret_id and Vault
// tokens must never travel unencrypted over a network.
func isSecureURL(raw string) bool {
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" {
		return false
	}
	switch u.Scheme {
	case "https":
		return true
	case "http":
		host := u.Hostname()
		if host == "localhost" {
			return true
		}
		ip := net.ParseIP(host)
		return ip != nil && ip.IsLoopback()
	}
	return false
}

// checkInsideRepo rejects empty and absolute paths and paths that leave the
// clone after cleaning (for example "../x" or "a/../../x").
func checkInsideRepo(p string) error {
	if p == "" {
		return errors.New("is required")
	}
	if filepath.IsAbs(p) {
		return fmt.Errorf("must be relative to the repository, got absolute path %q", p)
	}
	if !filepath.IsLocal(p) {
		return fmt.Errorf("must stay inside the repository, got %q", p)
	}
	return nil
}

// checkEnvironmentName rejects names that ansible-playbook would not pass
// through unchanged in "-e environment=<name>": its key=value parser splits
// on whitespace and interprets quotes and backslashes.
func checkEnvironmentName(name string) error {
	if name == "" {
		return errors.New("must not be empty")
	}
	for _, r := range name {
		if unicode.IsSpace(r) || unicode.IsControl(r) || r == '"' || r == '\'' || r == '\\' {
			return errors.New("must not contain whitespace, quotes, backslashes or control characters")
		}
	}
	return nil
}
