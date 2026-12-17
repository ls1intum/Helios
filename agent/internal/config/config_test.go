package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const validYAML = `
helios_url: https://helios.example.internal
token_file: /var/lib/helios-agent/token
poll_interval: 7s
repositories_dir: /srv/helios-agent/repositories
vault:
  address: https://vault.example
  role_id_file: /etc/helios-agent/vault-role-id
  secret_id_file: /etc/helios-agent/vault-secret-id
environments:
  artemis-test1.artemis.cit.tum.de:
    repository: ls1intum/artemis-ansible
    inventory: hosts
    inventory_group: artemistest1
    timeout: 20m
  staging1.artemis.cit.tum.de:
    repository: LS1Intum/Artemis-Ansible
    github_token_file: /etc/helios-agent/github-token
    inventory: inventories/staging/hosts
    inventory_group: artemis_staging1_nodes
    timeout: 30m
`

func writeConfig(t *testing.T, content string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "config.yaml")
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func mustFail(t *testing.T, content, wantInError string) {
	t.Helper()
	_, err := Load(writeConfig(t, content))
	if err == nil {
		t.Fatalf("expected an error containing %q, got none", wantInError)
	}
	if !strings.Contains(err.Error(), wantInError) {
		t.Fatalf("expected an error containing %q, got %v", wantInError, err)
	}
}

func TestLoad_validConfig(t *testing.T) {
	cfg, err := Load(writeConfig(t, validYAML))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.HeliosURL != "https://helios.example.internal" {
		t.Errorf("HeliosURL = %q", cfg.HeliosURL)
	}
	if cfg.TokenFile != "/var/lib/helios-agent/token" {
		t.Errorf("TokenFile = %q", cfg.TokenFile)
	}
	if cfg.PollInterval != 7*time.Second {
		t.Errorf("PollInterval = %v", cfg.PollInterval)
	}
	if cfg.RepositoriesDir != "/srv/helios-agent/repositories" {
		t.Errorf("RepositoriesDir = %q", cfg.RepositoriesDir)
	}
	if cfg.Vault == nil || *cfg.Vault != (Vault{
		Address:      "https://vault.example",
		RoleIDFile:   "/etc/helios-agent/vault-role-id",
		SecretIDFile: "/etc/helios-agent/vault-secret-id",
	}) {
		t.Errorf("Vault = %+v", cfg.Vault)
	}
	env, ok := cfg.Environments["staging1.artemis.cit.tum.de"]
	if !ok {
		t.Fatalf("environment missing: %+v", cfg.Environments)
	}
	if env != (EnvConfig{
		Repository:      "ls1intum/artemis-ansible", // lower-cased
		Inventory:       "inventories/staging/hosts",
		InventoryGroup:  "artemis_staging1_nodes",
		Timeout:         30 * time.Minute,
		GitHubTokenFile: "/etc/helios-agent/github-token",
	}) {
		t.Errorf("env = %+v", env)
	}
	if got := cfg.Environments["artemis-test1.artemis.cit.tum.de"].GitHubTokenFile; got != "" {
		t.Errorf("GitHubTokenFile without the key = %q, want empty", got)
	}
}

func TestLoad_defaultsPollInterval(t *testing.T) {
	cfg, err := Load(writeConfig(t, strings.Replace(validYAML, "poll_interval: 7s\n", "", 1)))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.PollInterval != 5*time.Second {
		t.Fatalf("PollInterval = %v, want 5s", cfg.PollInterval)
	}
}

func TestLoad_defaultsRepositoriesDir(t *testing.T) {
	cfg, err := Load(writeConfig(t, strings.Replace(validYAML, "repositories_dir: /srv/helios-agent/repositories\n", "", 1)))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.RepositoriesDir != "/var/lib/helios-agent/repositories" {
		t.Fatalf("RepositoriesDir = %q, want /var/lib/helios-agent/repositories", cfg.RepositoriesDir)
	}
}

func TestLoad_defaultsRepositoriesDirNextToTokenFile(t *testing.T) {
	yaml := strings.Replace(validYAML, "repositories_dir: /srv/helios-agent/repositories\n", "", 1)
	yaml = strings.Replace(yaml, "token_file: /var/lib/helios-agent/token", "token_file: /var/lib/helios-agent-artemis/token", 1)
	cfg, err := Load(writeConfig(t, yaml))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.RepositoriesDir != "/var/lib/helios-agent-artemis/repositories" {
		t.Fatalf("RepositoriesDir = %q, want /var/lib/helios-agent-artemis/repositories", cfg.RepositoriesDir)
	}
}

func TestLoad_makesRelativeRepositoriesDirAbsolute(t *testing.T) {
	cfg, err := Load(writeConfig(t, strings.Replace(validYAML,
		"repositories_dir: /srv/helios-agent/repositories", "repositories_dir: repos", 1)))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if !filepath.IsAbs(cfg.RepositoriesDir) {
		t.Fatalf("RepositoriesDir = %q, want absolute", cfg.RepositoriesDir)
	}
}

func TestLoad_requiresRepository(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "    repository: ls1intum/artemis-ansible\n", "", 1),
		`environments["artemis-test1.artemis.cit.tum.de"].repository is required`)
}

func TestLoad_rejectsInvalidRepository(t *testing.T) {
	for _, bad := range []string{"artemis-ansible", "a/b/c", "https://github.com/a/b", "../..", "./x", "a b/c"} {
		mustFail(t, strings.Replace(validYAML, "repository: ls1intum/artemis-ansible", "repository: \""+bad+"\"", 1),
			`environments["artemis-test1.artemis.cit.tum.de"].repository`)
	}
}

func TestLoad_rejectsAbsoluteInventory(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "inventory: hosts", "inventory: /etc/hosts", 1), "inventory")
}

func TestLoad_rejectsInventoryEscapingRepo(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "inventory: hosts", "inventory: ../hosts", 1), "inventory")
	mustFail(t, strings.Replace(validYAML, "inventory: hosts", "inventory: a/../../hosts", 1), "inventory")
}

func TestLoad_requiresInventory(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "    inventory: hosts\n", "", 1),
		`environments["artemis-test1.artemis.cit.tum.de"].inventory is required`)
}

func TestLoad_rejectsRelativeGitHubTokenFile(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "github_token_file: /etc/helios-agent/github-token",
		"github_token_file: github-token", 1), "github_token_file must be an absolute path")
}

func TestLoad_rejectsOldFormat(t *testing.T) {
	old := strings.Replace(validYAML, "repositories_dir: /srv/helios-agent/repositories\n",
		"deployment_repository:\n  dir: /opt/artemis-ansible\n  branch: main\nansible_inventory: hosts\n", 1)
	mustFail(t, old, "deployment_repository was replaced by repositories_dir and per-environment repository")
	mustFail(t, strings.Replace(validYAML, "repositories_dir: /srv/helios-agent/repositories\n", "ansible_inventory: hosts\n", 1),
		"ansible_inventory was replaced by per-environment inventory")
	mustFail(t, strings.Replace(validYAML, "    inventory: hosts\n", "    inventory: hosts\n    playbook: site.yml\n", 1),
		"playbook is no longer configured on the agent")
}

func TestLoad_rejectsEmptyInventoryGroup(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "inventory_group: artemistest1", "inventory_group: \"\"", 1), "inventory_group")
}

func TestLoad_rejectsNonPositiveTimeout(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "timeout: 20m", "timeout: 0s", 1), "timeout")
	mustFail(t, strings.Replace(validYAML, "timeout: 20m", "timeout: -1m", 1), "timeout")
	mustFail(t, strings.Replace(validYAML, "    timeout: 20m\n", "", 1), "timeout")
}

func TestLoad_rejectsEnvironmentNameThatAnsibleWouldSplit(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "  staging1.artemis.cit.tum.de:", "  \"staging1 extra=1\":", 1), "environment name")
}

func TestLoad_rejectsMissingHeliosURL(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "helios_url: https://helios.example.internal\n", "", 1), "helios_url")
}

func TestLoad_rejectsMissingTokenFile(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "token_file: /var/lib/helios-agent/token\n", "", 1), "token_file")
}

func TestLoad_acceptsEmptyAllowList(t *testing.T) {
	idx := strings.Index(validYAML, "environments:")
	for name, content := range map[string]string{
		"missing key": validYAML[:idx],
		"empty map":   validYAML[:idx] + "environments: {}\n",
		"null":        validYAML[:idx] + "environments:\n",
	} {
		cfg, err := Load(writeConfig(t, content))
		if err != nil {
			t.Fatalf("%s: Load: %v", name, err)
		}
		if len(cfg.Environments) != 0 {
			t.Fatalf("%s: Environments = %v, want none", name, cfg.Environments)
		}
	}
}

func TestLoad_missingFile(t *testing.T) {
	if _, err := Load(filepath.Join(t.TempDir(), "nope.yaml")); err == nil {
		t.Fatal("expected an error for a missing file")
	}
}

const vaultSection = `vault:
  address: https://vault.example
  role_id_file: /etc/helios-agent/vault-role-id
  secret_id_file: /etc/helios-agent/vault-secret-id
`

func TestLoad_vaultSectionIsOptional(t *testing.T) {
	cfg, err := Load(writeConfig(t, strings.Replace(validYAML, vaultSection, "", 1)))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.Vault != nil {
		t.Fatalf("Vault = %+v, want nil without a vault section", cfg.Vault)
	}
}

func TestLoad_rejectsIncompleteVaultSection(t *testing.T) {
	for _, tc := range []struct{ drop, want string }{
		{"  address: https://vault.example\n", "vault.address"},
		{"  role_id_file: /etc/helios-agent/vault-role-id\n", "vault.role_id_file"},
		{"  secret_id_file: /etc/helios-agent/vault-secret-id\n", "vault.secret_id_file"},
	} {
		mustFail(t, strings.Replace(validYAML, tc.drop, "", 1), tc.want)
	}
	mustFail(t, strings.Replace(validYAML, "role_id_file: /etc/helios-agent/vault-role-id", `role_id_file: "  "`, 1), "vault.role_id_file")
	mustFail(t, strings.Replace(validYAML, vaultSection, "vault:\n", 1), "vault")
	mustFail(t, strings.Replace(validYAML, vaultSection, "vault: {}\n", 1), "vault.address")
}

func TestLoad_rejectsNonHTTPVaultAddress(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "address: https://vault.example", "address: vault.example", 1), "vault.address")
}

func TestLoad_rejectsUnknownKeys(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "poll_interval: 7s", "pol_interval: 7s", 1), "pol_interval")
	mustFail(t, strings.Replace(validYAML, "repositories_dir:", "repository_dir:", 1), "repository_dir")
	mustFail(t, strings.Replace(validYAML, "    inventory: hosts", "    inventry: hosts", 1), "inventry")
	mustFail(t, strings.Replace(validYAML, "    timeout: 20m", "    timeout: 20m\n    timout: 5m", 1), "timout")
	mustFail(t, strings.Replace(validYAML, "  address: https://vault.example", "  address: https://vault.example\n  token: x", 1), "token")
}

func TestLoad_shippedExampleIsValid(t *testing.T) {
	cfg, err := Load(filepath.Join("..", "..", "config.example.yaml"))
	if err != nil {
		t.Fatalf("config.example.yaml: %v", err)
	}
	if cfg.Vault == nil {
		t.Fatal("config.example.yaml should show the vault section")
	}
}

func TestLoad_requiresHTTPSExceptForLoopback(t *testing.T) {
	for _, bad := range []string{"http://helios.example.internal", "http://10.0.0.5:8080", "ftp://helios.example.internal"} {
		mustFail(t, strings.Replace(validYAML, "helios_url: https://helios.example.internal", "helios_url: "+bad, 1), "helios_url")
	}
	for _, bad := range []string{"http://vault.example", "http://192.168.1.2:8200"} {
		mustFail(t, strings.Replace(validYAML, "address: https://vault.example", "address: "+bad, 1), "vault.address")
	}
	for _, ok := range []string{"http://localhost:8080", "http://127.0.0.1:8080", "http://[::1]:8080"} {
		yaml := strings.Replace(validYAML, "helios_url: https://helios.example.internal", "helios_url: "+ok, 1)
		yaml = strings.Replace(yaml, "address: https://vault.example", "address: "+ok, 1)
		if _, err := Load(writeConfig(t, yaml)); err != nil {
			t.Fatalf("loopback http URL %q rejected: %v", ok, err)
		}
	}
}

func TestValidRepository(t *testing.T) {
	for _, tc := range []struct {
		in   string
		want bool
	}{
		{"ls1intum/artemis-ansible", true},
		{"LS1Intum/Artemis-Ansible", true},
		{"a_b.c/d-e.f", true},
		{"", false},
		{"artemis-ansible", false},
		{"a/b/c", false},
		{"/a/b", false},
		{"a/", false},
		{"https://github.com/a/b", false},
		{"a b/c", false},
		{"a/b;id", false},
		{"../..", false}, // would leave repositories_dir
		{"./x", false},
	} {
		if got := ValidRepository(tc.in); got != tc.want {
			t.Errorf("ValidRepository(%q) = %v, want %v", tc.in, got, tc.want)
		}
	}
}

func TestValidBranch(t *testing.T) {
	for _, tc := range []struct {
		in   string
		want bool
	}{
		{"main", true},
		{"feature/helios-runner-wrappers", true},
		{"release-1.2_x", true},
		{"", false},
		{"-x", false},
		{"/x", false},
		{"a..b", false},
		{"main; touch x", false},
		{"a b", false},
		{"main\nfoo", false},
		{"$(id)", false},
	} {
		if got := ValidBranch(tc.in); got != tc.want {
			t.Errorf("ValidBranch(%q) = %v, want %v", tc.in, got, tc.want)
		}
	}
}

func TestValidPlaybookPath(t *testing.T) {
	for _, tc := range []struct {
		in   string
		want bool
	}{
		{"playbooks/helios-runner/artemis-tests-deploy.yml", true},
		{"site.yaml", true},
		{"a..b.yml", true}, // ".." only matters as a whole segment
		{"", false},
		{"/etc/x.yml", false},
		{"../x.yml", false},
		{"a/../x.yml", false},
		{"-x.yml", false},
		{"x.txt", false},
		{"x.yml.txt", false},
		{"a b.yml", false},
	} {
		if got := ValidPlaybookPath(tc.in); got != tc.want {
			t.Errorf("ValidPlaybookPath(%q) = %v, want %v", tc.in, got, tc.want)
		}
	}
}
