import { ChangeDetectionStrategy, Component, computed, input, numberAttribute } from '@angular/core';
import { RouterLink } from '@angular/router';
import { CopyBlockComponent } from '@app/components/copy-block/copy-block.component';
import { PageHeadingComponent } from '@app/components/page-heading/page-heading.component';
import { DividerModule } from 'primeng/divider';

/** The system user of the project's Helios Runner. */
const AGENT_USER = 'helios-agent-<project>';
/** Its home and state directory (token file, repository clones, SSH keys). */
const AGENT_HOME = '/var/lib/helios-agent-<project>';
/** Its configuration directory (config.yaml, optional GitHub token file). */
const CONFIG_DIR = '/etc/helios-agent/<project>';
/** The systemd instance of the project's Helios Runner. */
const UNIT = 'helios-agent@<project>';
/** Run a command as the agent user with its HOME, so Ansible and SSH find ~/.ansible and ~/.ssh. */
const AS_AGENT = `sudo -u ${AGENT_USER} env HOME=${AGENT_HOME}`;

/**
 * Guide for the operator of the VM that runs the Helios Runners (step ③ of the setup). The project admin does
 * the Helios part in the Helios guide and hands over the enrollment token and environment details. A VM runs one Helios Runner per project,
 * each with its own system user, home, SSH keys, configuration and systemd instance
 * (`helios-agent@<project>`). The guide is split into what is done once per VM and what is repeated for
 * every project. It follows what was done on the test VM: one-line commands (long heredocs break in some
 * terminals), `env HOME=…` instead of `sudo -H`, and `<…>` placeholders. The VM guide contains no secrets.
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
  heliosGuideLink = computed(() => `/repo/${this.repositoryId()}/environment/runner-setup/helios`);

  /** The scripts that automate this guide, for the VM operator. */
  readonly setupScriptsDocLink = 'https://github.com/ls1intum/Helios/blob/staging/docs/admin/helios-runner-scripts.rst';

  /** Done once per VM, shared by all Helios Runners on it. */
  readonly vmCommands = {
    packages: 'sudo apt-get update && sudo apt-get install -y git python3-venv openssh-client curl',
    venv: 'sudo python3 -m venv /opt/helios-agent/venv',
    ansible: 'sudo /opt/helios-agent/venv/bin/pip install ansible',
    build: 'CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o dist/helios-agent-linux-amd64 ./cmd/helios-agent',
    copyBinary: 'scp dist/helios-agent-linux-amd64 <vm-host>:helios-agent',
    installBinary: 'sudo install -m 0755 helios-agent /usr/local/bin/helios-agent',
    version: '/usr/local/bin/helios-agent -version',
    unitEdit: 'sudoedit /etc/systemd/system/helios-agent@.service',
    configRoot: 'sudo install -d -m 755 -o root -g root /etc/helios-agent',
  };

  /** Repeated for every project, with `<project>` replaced. */
  readonly commands = {
    user: `sudo useradd --system --home-dir ${AGENT_HOME} --create-home --shell /usr/sbin/nologin ${AGENT_USER}`,
    requirementsDownload: 'curl -fsSL -o /tmp/requirements.yml https://raw.githubusercontent.com/<owner>/<repository>/<branch>/requirements.yml',
    collections: `${AS_AGENT} /opt/helios-agent/venv/bin/ansible-galaxy collection install -r /tmp/requirements.yml`,
    sshDir: `sudo -u ${AGENT_USER} mkdir -p -m 700 ${AGENT_HOME}/.ssh`,
    sshKey: `sudo -u ${AGENT_USER} ssh-keygen -t ed25519 -N '' -f ${AGENT_HOME}/.ssh/id_<target> -C <project>-runner`,
    sshPublicKey: `sudo cat ${AGENT_HOME}/.ssh/id_<target>.pub`,
    sshConfig: `printf 'Host <target-host>\\n  User <ssh-user>\\n  IdentityFile ~/.ssh/id_<target>\\n  IdentitiesOnly yes\\n' | sudo -u ${AGENT_USER} tee -a ${AGENT_HOME}/.ssh/config > /dev/null`,
    sshConfigMode: `sudo -u ${AGENT_USER} chmod 600 ${AGENT_HOME}/.ssh/config`,
    sshHostKey: `${AS_AGENT} ssh <target-host> true`,
    configDir: `sudo install -d -m 750 -o root -g ${AGENT_USER} ${CONFIG_DIR}`,
    tokenFile: `sudo install -m 640 -o root -g ${AGENT_USER} /dev/null ${CONFIG_DIR}/github-token`,
    tokenEdit: `sudoedit ${CONFIG_DIR}/github-token`,
    configFile: `sudo install -m 640 -o root -g ${AGENT_USER} /dev/null ${CONFIG_DIR}/config.yaml`,
    configEdit: `sudoedit ${CONFIG_DIR}/config.yaml`,
    enrollmentFile: `sudo install -m 600 -o root -g root /dev/null ${CONFIG_DIR}/enrollment.env`,
    enrollmentEdit: `sudoedit ${CONFIG_DIR}/enrollment.env`,
    dropIn: `sudo systemctl edit ${UNIT}`,
    start: `sudo systemctl daemon-reload && sudo systemctl enable --now ${UNIT}`,
    registrationLog: `sudo journalctl -u ${UNIT} -n 50 --no-pager`,
    removeToken: `sudo rm ${AGENT_HOME}/token`,
    removeDropIn: `sudo rm -r /etc/systemd/system/${UNIT}.service.d ${CONFIG_DIR}/enrollment.env && sudo systemctl daemon-reload && sudo systemctl restart ${UNIT}`,
    follow: `sudo journalctl -u ${UNIT} -f`,
    restart: `sudo systemctl restart ${UNIT}`,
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
    # github_token_file: ${CONFIG_DIR}/github-token
`;

  /** The file of one project (here artemis) with several environments; every other project has its own file. */
  readonly exampleConfigYaml = `environments:
  artemis-test1.artemis.cit.tum.de:
    repository: ls1intum/artemis-ansible
    inventory: hosts
    inventory_group: artemistest1
    timeout: 20m
  artemis-test2.artemis.cit.tum.de:
    repository: ls1intum/artemis-ansible
    inventory: hosts
    inventory_group: artemistest2
    timeout: 20m
  artemis-staging1.artemis.cit.tum.de:
    repository: ls1intum/artemis-ansible
    inventory: hosts
    inventory_group: artemis_staging1_nodes
    timeout: 30m
`;

  /** The enrollment token lives in a root-only file: `Environment=` in a drop-in is readable by every local user (`systemctl show`). */
  readonly enrollmentFileContent = `HELIOS_ENROLLMENT_TOKEN=<enrollment-token>
`;

  readonly dropInContent = `[Service]
EnvironmentFile=${CONFIG_DIR}/enrollment.env
`;

  /** agent/packaging/helios-agent@.service with the Ansible venv on the PATH; `%i` is the project. */
  readonly systemdUnit = `[Unit]
Description=Helios deployment agent for project %i
Documentation=https://github.com/ls1intum/Helios/blob/staging/docs/admin/agents.rst
Wants=network-online.target
After=network-online.target

[Service]
Type=simple
User=helios-agent-%i
Group=helios-agent-%i
ExecStart=/usr/local/bin/helios-agent -config /etc/helios-agent/%i/config.yaml
Environment=PATH=/opt/helios-agent/venv/bin:/usr/bin:/bin
StateDirectory=helios-agent-%i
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
}
