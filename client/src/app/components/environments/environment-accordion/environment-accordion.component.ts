import { Component, computed, inject, input, output, ChangeDetectionStrategy } from '@angular/core';
import { EnvironmentDeployment, EnvironmentDto } from '@app/core/modules/openapi';
import { DeploymentStepperComponent } from '../deployment-stepper/deployment-stepper.component';
import { EnvironmentActionsComponent } from '../environment-actions/environment-actions.component';
import { DeploymentStateTagComponent } from '../deployment-state-tag/deployment-state-tag.component';
import { UserAvatarComponent } from '@app/components/user-avatar/user-avatar.component';
import { LockTagComponent } from '../lock-tag/lock-tag.component';
import { AccordionModule } from 'primeng/accordion';
import { TagModule } from 'primeng/tag';
import { DatePipe } from '@angular/common';
import { TimeAgoPipe } from '@app/pipes/time-ago.pipe';
import { TooltipModule } from 'primeng/tooltip';
import { EnvironmentDetailsComponent } from '../environment-details/environment-details.component';
import { SelectButtonModule } from 'primeng/selectbutton';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { EnvironmentStatusTagComponent } from '../environment-status-tag/environment-status-tag.component';
import { signal } from '@angular/core';
import { ButtonModule } from 'primeng/button';
import { GithubLinkButtonComponent } from '@app/components/github-link-button/github-link-button.component';
import { provideTablerIcons, TablerIconComponent } from 'angular-tabler-icons';
import { IconExternalLink, IconGitPullRequest, IconHistory, IconTag } from 'angular-tabler-icons/icons';
import { PermissionService } from '@app/core/services/permission.service';
import { AgentLogComponent } from '../agent-log/agent-log.component';
import { isAgentDeployment, isAgentOffline } from '../agent-deployment';
import { WorkflowJobsStatusComponent } from '../workflow-job-status/workflow-jobs-status.component';

@Component({
  selector: 'app-environment-accordion',
  imports: [
    AccordionModule,
    LockTagComponent,
    TagModule,
    UserAvatarComponent,
    TimeAgoPipe,
    ButtonModule,
    DeploymentStateTagComponent,
    TooltipModule,
    TablerIconComponent,
    EnvironmentActionsComponent,
    EnvironmentDetailsComponent,
    DeploymentStepperComponent,
    SelectButtonModule,
    FormsModule,
    RouterLink,
    EnvironmentStatusTagComponent,
    WorkflowJobsStatusComponent,
    GithubLinkButtonComponent,
    AgentLogComponent,
  ],
  providers: [
    provideTablerIcons({
      IconTag,
      IconGitPullRequest,
      IconHistory,
      IconExternalLink,
    }),
  ],
  changeDetection: ChangeDetectionStrategy.Eager,
  templateUrl: './environment-accordion.component.html',
})
export class EnvironmentAccordionComponent {
  readonly environment = input.required<EnvironmentDto>();
  readonly deployable = input<boolean>(false);
  readonly canViewAllEnvironments = input<boolean>(false);
  readonly timeUntilReservationExpires = input<number | undefined>(undefined);
  readonly isLockedByCurrentUser = input<boolean>(false);
  /** A cancellation of the latest deployment was sent and has not been answered yet. */
  readonly cancelPending = input<boolean>(false);

  readonly deploy = output<EnvironmentDto>();
  readonly unlock = output<{ event: Event; environment: EnvironmentDto }>();
  readonly extend = output<{ event: Event; environment: EnvironmentDto }>();
  readonly lock = output<EnvironmentDto>();
  readonly cancelDeployment = output<EnvironmentDto>();

  showLatestDeployment = signal<boolean>(true);

  private datePipe = inject(DatePipe);
  private permissionService = inject(PermissionService);

  readonly agentOffline = computed(() => isAgentOffline(this.environment()));
  readonly latestDeploymentId = computed(() => this.environment().latestDeployment?.id);
  /** The log is only readable with write permission (the server enforces the same rule). */
  readonly showAgentLog = computed(() => isAgentDeployment(this.environment()) && this.permissionService.hasWritePermission());
  /**
   * GitHub workflow job details only exist for the GitHub method; a Helios Runner environment may still carry the run link of an
   * earlier GitHub deployment, which GitHub may no longer find.
   */
  readonly showWorkflowJobs = computed(() => this.environment().deploymentMethod !== 'AGENT');

  onDeploy(event: Event) {
    event.stopPropagation();
    this.deploy.emit(this.environment());
  }

  onUnlock(event: Event) {
    this.unlock.emit({ event, environment: this.environment() });
  }

  onExtend(event: Event) {
    this.extend.emit({ event, environment: this.environment() });
  }

  onLock(event: Event) {
    event.stopPropagation();
    this.lock.emit(this.environment());
  }

  onCancel(event: Event) {
    event.stopPropagation();
    this.cancelDeployment.emit(this.environment());
  }

  getDeploymentTime(environment: EnvironmentDto) {
    const date = environment.latestDeployment?.updatedAt;
    return date ? this.datePipe.transform(date, 'd MMMM y, h:mm a') : null;
  }

  openExternalLink(event: MouseEvent, link?: string): void {
    event.stopPropagation();
    if (link) {
      window.open(this.getFullUrl(link), '_blank');
    }
  }

  getFullUrl(url: string): string {
    if (url && !url.startsWith('http') && !url.startsWith('https')) {
      return 'http://' + url;
    }
    return url;
  }

  // A semantic-version ref (e.g. v1.2.3) is a git tag, not a branch, so there is no branch page to link to.
  isTagRef(deployment: EnvironmentDeployment): boolean {
    return !!deployment.ref && /^v?\d+\.\d+\.\d+/.test(deployment.ref);
  }

  getPrLink() {
    return ['/repo', this.environment().repository?.id, 'ci-cd', 'pr', this.environment().latestDeployment?.pullRequestNumber?.toString()];
  }

  getBranchLink() {
    return ['/repo', this.environment().repository?.id, 'ci-cd', 'branch', this.environment().latestDeployment?.ref];
  }
}
