import { ChangeDetectionStrategy, Component, computed, input, numberAttribute } from '@angular/core';
import { RouterLink } from '@angular/router';
import { CopyBlockComponent } from '@app/components/copy-block/copy-block.component';
import { PageHeadingComponent } from '@app/components/page-heading/page-heading.component';
import { DividerModule } from 'primeng/divider';

/** The agent's home and state directory (token file, repository clones, SSH keys). */
const AGENT_HOME = '/var/lib/helios-agent';
/** Run a command as the agent user with its HOME, so Ansible and SSH find ~/.ansible and ~/.ssh. */
const AS_AGENT = `sudo -u helios-agent env HOME=${AGENT_HOME}`;

/**
 * Guide for the operator of the VM that runs the Helios Runner. It follows what was done on the test
 * VM: one-line commands (long heredocs break in some terminals), `env HOME=…` instead of `sudo -H`,
 * and `<…>` placeholders. The VM guide contains no secrets.
 */
@Component({
  selector: 'app-runner-setup-vm',
  imports: [PageHeadingComponent, CopyBlockComponent, DividerModule, RouterLink],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './runner-setup-vm.component.html',
})
export class RunnerSetupVmComponent {
  repositoryId = input.required({ transform: numberAttribute });

  playbookGuideLink = computed(() => `/repo/${this.repositoryId()}/environment/runner-setup/playbook`);

  readonly commands = {
    packages: 'sudo apt-get update && sudo apt-get install -y git python3-venv openssh-client',
    user: `sudo useradd --system --home-dir ${AGENT_HOME} --create-home --shell /usr/sbin/nologin helios-agent`,
    venv: 'sudo python3 -m venv /opt/helios-agent/venv',
    ansible: 'sudo /opt/helios-agent/venv/bin/pip install ansible',
    requirementsDownload: 'curl -fsSL -o /tmp/requirements.yml https://raw.githubusercontent.com/<owner>/<repository>/<branch>/requirements.yml',
    collections: `${AS_AGENT} /opt/helios-agent/venv/bin/ansible-galaxy collection install -r /tmp/requirements.yml`,
    sshDir: `sudo -u helios-agent mkdir -p -m 700 ${AGENT_HOME}/.ssh`,
    sshKey: `sudo -u helios-agent ssh-keygen -t ed25519 -N '' -f ${AGENT_HOME}/.ssh/id_<target> -C helios-runner`,
    sshPublicKey: `sudo cat ${AGENT_HOME}/.ssh/id_<target>.pub`,
    sshConfig: `printf 'Host <target-host>\\n  User <ssh-user>\\n  IdentityFile ~/.ssh/id_<target>\\n  IdentitiesOnly yes\\n' | sudo -u helios-agent tee -a ${AGENT_HOME}/.ssh/config > /dev/null`,
    sshConfigMode: `sudo -u helios-agent chmod 600 ${AGENT_HOME}/.ssh/config`,
    sshHostKey: `${AS_AGENT} ssh <target-host> true`,
    configDir: 'sudo install -d -m 750 -o root -g helios-agent /etc/helios-agent',
    tokenFile: 'sudo install -m 640 -o root -g helios-agent /dev/null /etc/helios-agent/github-token',
    tokenEdit: 'sudoedit /etc/helios-agent/github-token',
    build: 'CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o dist/helios-agent-linux-amd64 ./cmd/helios-agent',
    copyBinary: 'scp dist/helios-agent-linux-amd64 <vm-host>:helios-agent',
    installBinary: 'sudo install -m 0755 helios-agent /usr/local/bin/helios-agent',
    version: '/usr/local/bin/helios-agent -version',
    configFile: 'sudo install -m 640 -o root -g helios-agent /dev/null /etc/helios-agent/config.yaml',
    configEdit: 'sudoedit /etc/helios-agent/config.yaml',
    unitEdit: 'sudoedit /etc/systemd/system/helios-agent.service',
    dropIn: 'sudo systemctl edit helios-agent',
    start: 'sudo systemctl daemon-reload && sudo systemctl enable --now helios-agent',
    registrationLog: 'sudo journalctl -u helios-agent -n 50 --no-pager',
    revert: 'sudo systemctl revert helios-agent && sudo systemctl restart helios-agent',
    follow: 'sudo journalctl -u helios-agent -f',
    restart: 'sudo systemctl restart helios-agent',
  };

  readonly configYaml = `helios_url: <helios-url>
token_file: ${AGENT_HOME}/token
poll_interval: 5s
repositories_dir: ${AGENT_HOME}/repositories
environments:
  <environment-name>:
    repository: <owner>/<repository>
    inventory: hosts
    inventory_group: <inventory-group>
    timeout: 20m
    # Only for a private playbook repository:
    # github_token_file: /etc/helios-agent/github-token
`;

  /** A runner serving several projects: one entry per environment, each pinned to one playbook repository. */
  readonly exampleConfigYaml = `environments:
  artemis-test1.artemis.cit.tum.de:
    repository: ls1intum/artemis-ansible
    inventory: hosts
    inventory_group: artemistest1
    timeout: 20m
  artemis-staging1.artemis.cit.tum.de:
    repository: ls1intum/artemis-ansible
    inventory: hosts
    inventory_group: artemis_staging1_nodes
    timeout: 30m
  <other-environment-name>:
    repository: <owner>/<private-repository>
    inventory: inventory/hosts.yml
    inventory_group: <inventory-group>
    timeout: 15m
    github_token_file: /etc/helios-agent/<project>-token
`;

  readonly dropInContent = `[Service]
Environment=HELIOS_ENROLLMENT_TOKEN=<enrollment-token>
`;

  /** agent/packaging/helios-agent.service with the Ansible venv on the PATH. */
  readonly systemdUnit = `[Unit]
Description=Helios deployment agent
Documentation=https://github.com/ls1intum/Helios/blob/staging/docs/admin/agents.rst
Wants=network-online.target
After=network-online.target

[Service]
Type=simple
User=helios-agent
Group=helios-agent
ExecStart=/usr/local/bin/helios-agent -config /etc/helios-agent/config.yaml
Environment=PATH=/opt/helios-agent/venv/bin:/usr/bin:/bin
StateDirectory=helios-agent
StateDirectoryMode=0700
UMask=0077
Restart=on-failure
RestartSec=10s
KillMode=mixed
TimeoutStopSec=30s
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=full

[Install]
WantedBy=multi-user.target
`;

  /** The admin API needs the repository header: it decides the admin role and which environments may be assigned. */
  private repositoryHeaders = computed(() => `-H "Authorization: Bearer <admin-token>" -H "X-Repository-Id: ${this.repositoryId()}"`);

  createAgent = computed(
    () =>
      `curl -sS -X POST <helios-url>/api/agents ${this.repositoryHeaders()} -H "Content-Type: application/json" -d '{"name":"<agent-name>","environmentIds":[<environment-id>]}'`
  );

  assignEnvironments = computed(
    () =>
      `curl -sS -X PUT <helios-url>/api/agents/<agent-id>/environments ${this.repositoryHeaders()} -H "Content-Type: application/json" -d '{"environmentIds":[<environment-id>]}'`
  );

  listAgents = computed(() => `curl -sS <helios-url>/api/agents ${this.repositoryHeaders()}`);
}
