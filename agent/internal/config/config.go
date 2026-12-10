// Package config loads and validates the agent's config.yaml.
//
// The environments map is the agent's allow-list: a job is only ever run for
// an environment name that is a key of it, with the playbook, inventory group
// and timeout configured here. Everything path-like stays inside the clone of
// the deployment repository.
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

// DefaultBranch is used when deployment_repository.branch is not set.
const DefaultBranch = "main"

// branchPattern is the branch syntax the repository update accepts.
var branchPattern = regexp.MustCompile(`^[A-Za-z0-9._/-]+$`)

// Config is the validated agent configuration.
type Config struct {
	HeliosURL            string
	TokenFile            string
	PollInterval         time.Duration
	DeploymentRepository Repository
	// AnsibleInventory is relative to DeploymentRepository.Dir.
	AnsibleInventory string
	// Environments is the allow-list, keyed by the exact Helios environment name.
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

// Repository is the local clone of the deployment repository.
type Repository struct {
	// Dir is absolute after Load.
	Dir    string
	Branch string
}

// EnvConfig describes how one allow-listed environment is deployed.
type EnvConfig struct {
	InventoryGroup string
	// Playbook is relative to Repository.Dir.
	Playbook string
	Timeout  time.Duration
}

type fileConfig struct {
	HeliosURL            string        `yaml:"helios_url"`
	TokenFile            string        `yaml:"token_file"`
	PollInterval         time.Duration `yaml:"poll_interval"`
	DeploymentRepository struct {
		Dir    string `yaml:"dir"`
		Branch string `yaml:"branch"`
	} `yaml:"deployment_repository"`
	AnsibleInventory string                   `yaml:"ansible_inventory"`
	Vault            *fileVault               `yaml:"vault"`
	Environments     map[string]fileEnvConfig `yaml:"environments"`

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
	InventoryGroup string        `yaml:"inventory_group"`
	Playbook       string        `yaml:"playbook"`
	Timeout        time.Duration `yaml:"timeout"`
}

// Load reads and validates the configuration file at path.
func Load(path string) (Config, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return Config{}, fmt.Errorf("read config: %w", err)
	}
	var fc fileConfig
	dec := yaml.NewDecoder(bytes.NewReader(raw))
	dec.KnownFields(true) // reject unknown and misspelled keys
	if err := dec.Decode(&fc); err != nil {
		return Config{}, fmt.Errorf("parse config %s: %w", path, err)
	}
	var keys map[string]any
	if err := yaml.Unmarshal(raw, &keys); err == nil {
		_, fc.vaultKeyPresent = keys["vault"]
	}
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
		HeliosURL:        strings.TrimSpace(fc.HeliosURL),
		TokenFile:        fc.TokenFile,
		PollInterval:     fc.PollInterval,
		AnsibleInventory: fc.AnsibleInventory,
		DeploymentRepository: Repository{
			Dir:    fc.DeploymentRepository.Dir,
			Branch: fc.DeploymentRepository.Branch,
		},
		Environments: make(map[string]EnvConfig, len(fc.Environments)),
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

	if cfg.DeploymentRepository.Dir == "" {
		fail("deployment_repository.dir is required")
	} else if abs, err := filepath.Abs(cfg.DeploymentRepository.Dir); err != nil {
		fail("deployment_repository.dir: %v", err)
	} else {
		cfg.DeploymentRepository.Dir = abs
	}
	if cfg.DeploymentRepository.Branch == "" {
		cfg.DeploymentRepository.Branch = DefaultBranch
	} else if strings.HasPrefix(cfg.DeploymentRepository.Branch, "-") {
		fail("deployment_repository.branch must not start with '-'")
	} else if !branchPattern.MatchString(cfg.DeploymentRepository.Branch) {
		fail("deployment_repository.branch must match %s, got %q", branchPattern, cfg.DeploymentRepository.Branch)
	}

	if err := checkInsideRepo(cfg.AnsibleInventory); err != nil {
		fail("ansible_inventory %v", err)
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

	if len(fc.Environments) == 0 {
		fail("environments must list at least one environment (the allow-list)")
	}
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
		if strings.TrimSpace(env.InventoryGroup) == "" {
			fail("environments[%q].inventory_group is required", name)
		}
		if err := checkInsideRepo(env.Playbook); err != nil {
			fail("environments[%q].playbook %v", name, err)
		}
		if env.Timeout <= 0 {
			fail("environments[%q].timeout must be positive, got %v", name, env.Timeout)
		}
		cfg.Environments[name] = EnvConfig{InventoryGroup: env.InventoryGroup, Playbook: env.Playbook, Timeout: env.Timeout}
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
		return fmt.Errorf("must be relative to deployment_repository.dir, got absolute path %q", p)
	}
	if !filepath.IsLocal(p) {
		return fmt.Errorf("must stay inside deployment_repository.dir, got %q", p)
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
