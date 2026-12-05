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
deployment_repository:
  dir: /opt/artemis-ansible
  branch: release
ansible_inventory: hosts
vault:
  address: https://vault.example
environments:
  artemis-test1.artemis.cit.tum.de:
    inventory_group: artemistest1
    playbook: playbooks/artemis-tests/artemis-tests.yml
    timeout: 20m
  staging1.artemis.cit.tum.de:
    inventory_group: artemis_staging1_nodes
    playbook: playbooks/artemis-staging1/nodes-version-update.yml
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
	if cfg.DeploymentRepository.Dir != "/opt/artemis-ansible" || cfg.DeploymentRepository.Branch != "release" {
		t.Errorf("DeploymentRepository = %+v", cfg.DeploymentRepository)
	}
	if cfg.AnsibleInventory != "hosts" {
		t.Errorf("AnsibleInventory = %q", cfg.AnsibleInventory)
	}
	env, ok := cfg.Environments["staging1.artemis.cit.tum.de"]
	if !ok {
		t.Fatalf("environment missing: %+v", cfg.Environments)
	}
	if env.InventoryGroup != "artemis_staging1_nodes" ||
		env.Playbook != "playbooks/artemis-staging1/nodes-version-update.yml" ||
		env.Timeout != 30*time.Minute {
		t.Errorf("env = %+v", env)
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

func TestLoad_defaultsBranchToMain(t *testing.T) {
	cfg, err := Load(writeConfig(t, strings.Replace(validYAML, "  branch: release\n", "", 1)))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.DeploymentRepository.Branch != "main" {
		t.Fatalf("Branch = %q, want main", cfg.DeploymentRepository.Branch)
	}
}

func TestLoad_makesRelativeRepoDirAbsolute(t *testing.T) {
	cfg, err := Load(writeConfig(t, strings.Replace(validYAML, "dir: /opt/artemis-ansible", "dir: repo", 1)))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if !filepath.IsAbs(cfg.DeploymentRepository.Dir) {
		t.Fatalf("Dir = %q, want absolute", cfg.DeploymentRepository.Dir)
	}
}

func TestLoad_rejectsAbsolutePlaybook(t *testing.T) {
	mustFail(t, strings.Replace(validYAML,
		"playbook: playbooks/artemis-tests/artemis-tests.yml",
		"playbook: /etc/evil.yml", 1), "playbook")
}

func TestLoad_rejectsPlaybookEscapingRepo(t *testing.T) {
	mustFail(t, strings.Replace(validYAML,
		"playbook: playbooks/artemis-tests/artemis-tests.yml",
		"playbook: playbooks/../../outside.yml", 1), "playbook")
}

func TestLoad_rejectsAbsoluteInventory(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "ansible_inventory: hosts", "ansible_inventory: /etc/hosts", 1), "ansible_inventory")
}

func TestLoad_rejectsInventoryEscapingRepo(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "ansible_inventory: hosts", "ansible_inventory: ../hosts", 1), "ansible_inventory")
}

func TestLoad_rejectsEmptyRepoDir(t *testing.T) {
	mustFail(t, strings.Replace(validYAML, "  dir: /opt/artemis-ansible\n", "", 1), "deployment_repository.dir")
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

func TestLoad_rejectsEmptyAllowList(t *testing.T) {
	idx := strings.Index(validYAML, "environments:")
	mustFail(t, validYAML[:idx], "environments")
}

func TestLoad_missingFile(t *testing.T) {
	if _, err := Load(filepath.Join(t.TempDir(), "nope.yaml")); err == nil {
		t.Fatal("expected an error for a missing file")
	}
}
