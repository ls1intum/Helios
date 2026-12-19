import { ChangeDetectionStrategy, Component, computed, input, numberAttribute } from '@angular/core';
import { RouterLink } from '@angular/router';
import { CopyBlockComponent } from '@app/components/copy-block/copy-block.component';
import { PageHeadingComponent } from '@app/components/page-heading/page-heading.component';
import { getGitRepoSettingsOptions } from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { injectQuery } from '@tanstack/angular-query-experimental';

/**
 * Guide for the project admin: the Helios part of setting up a Helios Runner. It comes after the playbook
 * guide and before the VM guide: create the Helios Runner, hand the enrollment token and the environment
 * details to the VM operator, wait until the Helios Runner is online, then switch the environments to it.
 * The agent API is admin only, so every call carries the repository header.
 */
@Component({
  selector: 'app-runner-setup-helios',
  imports: [PageHeadingComponent, CopyBlockComponent, RouterLink],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './runner-setup-helios.component.html',
})
export class RunnerSetupHeliosComponent {
  repositoryId = input.required({ transform: numberAttribute });

  playbookGuideLink = computed(() => `/repo/${this.repositoryId()}/environment/runner-setup/playbook`);
  vmGuideLink = computed(() => `/repo/${this.repositoryId()}/environment/runner-setup/vm`);
  environmentListLink = computed(() => `/repo/${this.repositoryId()}/environment/list`);

  settingsQuery = injectQuery(() => ({
    ...getGitRepoSettingsOptions({ path: { repositoryId: this.repositoryId() } }),
    enabled: () => !!this.repositoryId(),
  }));

  /** The project default playbook location as `owner/repository@branch:path`, or null if none is set. */
  defaultPlaybook = computed(() => {
    const settings = this.settingsQuery.data();
    if (!settings?.playbookRepository || !settings.playbookPath) {
      return null;
    }
    return `${settings.playbookRepository}@${settings.playbookBranch ?? ''}:${settings.playbookPath}`;
  });

  /** The admin API needs the repository header: it decides the admin role and which environments may be assigned. */
  private repositoryHeaders = computed(() => `-H "Authorization: Bearer <admin-token>" -H "X-Repository-Id: ${this.repositoryId()}"`);

  createAgent = computed(
    () =>
      `curl -sS -X POST <helios-url>/api/agents ${this.repositoryHeaders()} -H "Content-Type: application/json" -d '{"name":"<project>-runner","environmentIds":[<environment-id>]}'`
  );

  assignEnvironments = computed(
    () =>
      `curl -sS -X PUT <helios-url>/api/agents/<agent-id>/environments ${this.repositoryHeaders()} -H "Content-Type: application/json" -d '{"environmentIds":[<environment-id>]}'`
  );

  releaseEnvironments = computed(
    () => `curl -sS -X PUT <helios-url>/api/agents/<agent-id>/environments ${this.repositoryHeaders()} -H "Content-Type: application/json" -d '{"environmentIds":[]}'`
  );

  disableAgent = computed(
    () => `curl -sS -X PUT <helios-url>/api/agents/<agent-id>/enabled ${this.repositoryHeaders()} -H "Content-Type: application/json" -d '{"enabled":false}'`
  );

  listAgents = computed(() => `curl -sS <helios-url>/api/agents ${this.repositoryHeaders()}`);
}
