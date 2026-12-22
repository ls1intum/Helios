import { ChangeDetectionStrategy, Component, computed, effect, inject, input, numberAttribute, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { CopyBlockComponent } from '@app/components/copy-block/copy-block.component';
import { PageHeadingComponent } from '@app/components/page-heading/page-heading.component';
import { EnvironmentDto } from '@app/core/modules/openapi';
import {
  getAllEnabledEnvironmentsQueryKey,
  getAllEnvironmentsOptions,
  getAllEnvironmentsQueryKey,
  getGitRepoSettingsOptions,
  getGitRepoSettingsQueryKey,
  updateGitRepoSettingsMutation,
} from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { PermissionService } from '@app/core/services/permission.service';
import { injectMutation, injectQuery, QueryClient } from '@tanstack/angular-query-experimental';
import { MessageService } from 'primeng/api';
import { ButtonModule } from 'primeng/button';
import { DividerModule } from 'primeng/divider';
import { InputTextModule } from 'primeng/inputtext';
import { MessageModule } from 'primeng/message';
import { TableModule } from 'primeng/table';
import { TagModule } from 'primeng/tag';

type PlaybookSource = 'default' | 'override' | 'none';

const DEFAULT_BRANCH = 'main';

/**
 * Guide for writing the Ansible playbook the Helios Runner runs, with the project default playbook
 * location and the effective location of every environment of the repository.
 */
@Component({
  selector: 'app-runner-setup-playbook',
  imports: [PageHeadingComponent, CopyBlockComponent, FormsModule, ButtonModule, InputTextModule, MessageModule, TableModule, TagModule, DividerModule, RouterLink],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './runner-setup-playbook.component.html',
})
export class RunnerSetupPlaybookComponent {
  private queryClient = inject(QueryClient);
  private messageService = inject(MessageService);
  private permissionService = inject(PermissionService);

  repositoryId = input.required({ transform: numberAttribute });

  /** The environment edit page is for admins only. */
  canEditEnvironments = computed(() => this.permissionService.isAdmin());
  vmGuideLink = computed(() => `/repo/${this.repositoryId()}/environment/runner-setup/vm`);
  heliosGuideLink = computed(() => `/repo/${this.repositoryId()}/environment/runner-setup/helios`);

  readonly examplePlaybook = EXAMPLE_PLAYBOOK;
  readonly exampleHosts = EXAMPLE_HOSTS;
  readonly exampleRequirements = EXAMPLE_REQUIREMENTS;
  readonly repositoryLayout = REPOSITORY_LAYOUT;
  readonly agentCommand = AGENT_COMMAND;
  readonly operatorConfigEntry = OPERATOR_CONFIG_ENTRY;

  settingsQuery = injectQuery(() => ({
    ...getGitRepoSettingsOptions({ path: { repositoryId: this.repositoryId() } }),
    enabled: () => !!this.repositoryId(),
  }));

  environmentsQuery = injectQuery(() => getAllEnvironmentsOptions());

  repository = signal('');
  branch = signal('');
  path = signal('');

  private savedDefault = computed(() => {
    const settings = this.settingsQuery.data();
    return { repository: settings?.playbookRepository ?? '', branch: settings?.playbookBranch ?? '', path: settings?.playbookPath ?? '' };
  });

  /**
   * The location to send: repository and path empty clears the default, so all three are sent empty
   * (the branch input is prefilled with main); otherwise the three trimmed fields.
   */
  private enteredDefault = computed(() => {
    const repository = this.repository().trim();
    const path = this.path().trim();
    if (repository === '' && path === '') {
      return { repository: '', branch: '', path: '' };
    }
    return { repository, branch: this.branch().trim(), path };
  });

  /** All three fields set, or repository and path empty (clears the default); the server rejects anything else. */
  isComplete = computed(() => {
    const entered = this.enteredDefault();
    const filled = [entered.repository, entered.branch, entered.path].filter(value => value !== '').length;
    return filled === 0 || filled === 3;
  });

  hasChanges = computed(() => {
    const saved = this.savedDefault();
    const entered = this.enteredDefault();
    return entered.repository !== saved.repository || entered.branch !== saved.branch || entered.path !== saved.path;
  });

  updateSettings = injectMutation(() => ({
    ...updateGitRepoSettingsMutation(),
    onSuccess: () => {
      this.messageService.add({ severity: 'success', summary: 'Playbook', detail: 'The project default playbook was saved.' });
      this.queryClient.invalidateQueries({ queryKey: getGitRepoSettingsQueryKey({ path: { repositoryId: this.repositoryId() } }) });
      this.queryClient.invalidateQueries({ queryKey: getAllEnvironmentsQueryKey() });
      this.queryClient.invalidateQueries({ queryKey: getAllEnabledEnvironmentsQueryKey() });
    },
    onError: () => {
      this.messageService.add({ severity: 'error', summary: 'Playbook', detail: 'The project default playbook could not be saved. Check the repository, branch and path.' });
    },
  }));

  environmentRows = computed(() =>
    (this.environmentsQuery.data() ?? []).map(environment => ({
      environment,
      label: environment.displayName?.trim() || environment.name,
      location: environment.effectivePlaybook,
      source: playbookSource(environment),
    }))
  );

  constructor() {
    // Show the saved default whenever it is loaded or saved.
    effect(() => {
      const saved = this.savedDefault();
      this.repository.set(saved.repository);
      // Without a default, the branch is prefilled with main, so repository and path are enough.
      this.branch.set(saved.branch || DEFAULT_BRANCH);
      this.path.set(saved.path);
    });
  }

  saveDefault() {
    if (!this.isComplete()) {
      return;
    }
    const entered = this.enteredDefault();
    this.updateSettings.mutate({
      path: { repositoryId: this.repositoryId() },
      // Only the playbook keys: the lock thresholds stay unchanged when omitted.
      body: { playbookRepository: entered.repository, playbookBranch: entered.branch, playbookPath: entered.path },
    });
  }
}

const playbookSource = (environment: EnvironmentDto): PlaybookSource => {
  if (!environment.effectivePlaybook) {
    return 'none';
  }
  return environment.effectivePlaybookIsDefault ? 'default' : 'override';
};

const AGENT_COMMAND = `ansible-playbook <path> -i <inventory> --limit <inventory_group> \\
  -e artifact_ref=<commit SHA> -e environment=<environment name>`;

const REPOSITORY_LAYOUT = `<owner>/<repository>
├── ansible.cfg           optional; applies, because the clone is the working directory
├── hosts                 the inventory (inventory in the Helios Runner configuration)
├── requirements.yml      collections, installed on the Helios Runner VM
└── playbooks/
    └── deploy.yml        the path you set in Helios`;

const EXAMPLE_PLAYBOOK = `---
# Deploys the Docker image of one commit to the servers of the inventory group given with --limit.
# The Helios Runner calls it as
#
#   ansible-playbook playbooks/deploy.yml -i hosts --limit test1 \\
#     -e artifact_ref=<40-hex commit SHA> -e environment=<Helios environment name>
#
# It first checks on the Helios Runner VM that the image ghcr.io/<owner>/<image>:sha-<commit> exists, so a
# commit without an image fails before any server is contacted. Then it runs, as the deployment user, the one
# command the sudoers rule of that user permits.
#
# "environment" is a reserved name in Ansible, so this playbook ignores it (Ansible prints a warning).

- name: Deploy a commit to the test servers
  hosts: tests
  gather_facts: false
  strategy: linear
  remote_user: deployment
  vars:
    image_owner: "<owner>"
    image_name: "<image>"
    manifest_types:
      - application/vnd.oci.image.index.v1+json
      - application/vnd.oci.image.manifest.v1+json
      - application/vnd.docker.distribution.manifest.list.v2+json
      - application/vnd.docker.distribution.manifest.v2+json

  tasks:
    - name: Check the commit and its image on the Helios Runner VM
      run_once: true
      delegate_to: localhost
      block:
        - name: Check that artifact_ref is a full commit SHA
          ansible.builtin.assert:
            that:
              - artifact_ref is defined
              - artifact_ref is string
              - "artifact_ref is match('^[0-9a-f]{40}\\\\Z')"
            fail_msg: "artifact_ref must be a full 40-character lowercase commit SHA."
            quiet: true

        - name: Request an anonymous pull token
          ansible.builtin.uri:
            url: "https://ghcr.io/token?scope=repository:{{ image_owner }}/{{ image_name }}:pull"
            return_content: true
          register: ghcr_token
          no_log: true

        - name: Look up the image of the commit
          ansible.builtin.uri:
            url: "https://ghcr.io/v2/{{ image_owner }}/{{ image_name }}/manifests/sha-{{ artifact_ref }}"
            method: HEAD
            headers:
              Authorization: "Bearer {{ ghcr_token.json.token }}"
              Accept: "{{ manifest_types | join(', ') }}"
            status_code: [200, 404]
          register: ghcr_manifest
          no_log: true

        - name: Require the image of the commit
          ansible.builtin.assert:
            that: ghcr_manifest.status == 200
            fail_msg: "ghcr.io/{{ image_owner }}/{{ image_name }}:sha-{{ artifact_ref }} does not exist."

    # The sudoers rule of the deployment user permits exactly this command line.
    - name: Restart the application with the image of the commit
      ansible.builtin.command:
        argv:
          - sudo
          - -n
          - /usr/bin/bash
          - /opt/app/deploy.sh
          - restart
          - "sha-{{ artifact_ref }}"
      changed_when: true
`;

const EXAMPLE_HOSTS = `[test1]
<test1-host>

[test2]
<test2-host>

[tests:children]
test1
test2
`;

const EXAMPLE_REQUIREMENTS = `---
# Collections the playbooks use. The example needs only ansible.builtin;
# add yours here, for example:
collections:
  - name: community.general
`;

const OPERATOR_CONFIG_ENTRY = `environments:
  <environment-name>:
    repository: <owner>/<repository>
    inventory: hosts
    inventory_group: test1
    timeout: 20m
    # Only for a private repository:
    # github_token_file: /etc/helios-agent/github-token`;
