import { Component, inject, input, output, computed, ChangeDetectionStrategy } from '@angular/core';
import { UserAvatarComponent } from '@app/components/user-avatar/user-avatar.component';
import { EnvironmentDeployment, EnvironmentDto } from '@app/core/modules/openapi';
import { LockTimeComponent } from '../lock-time/lock-time.component';
import { ButtonModule } from 'primeng/button';
import { ButtonGroupModule } from 'primeng/buttongroup';
import { TooltipModule } from 'primeng/tooltip';
import { TagModule } from 'primeng/tag';
import { RouterLink } from '@angular/router';
import { KeycloakService } from '@app/core/services/keycloak/keycloak.service';
import { PermissionService } from '@app/core/services/permission.service';
import { TumIdentityService } from '@app/core/services/tum-identity.service';
import { isAgentCancellable, isAgentDeployment } from '../agent-deployment';
import { EnvironmentReviewersComponent } from '../environment-reviewers/environment-reviewers.component';
import { provideTablerIcons, TablerIconComponent } from 'angular-tabler-icons';
import { IconCloudUpload, IconLink, IconLock, IconLockOpen, IconLockPlus, IconPencil, IconX } from 'angular-tabler-icons/icons';

type DeploymentState = NonNullable<EnvironmentDeployment['state']>;

const ACTIVE_DEPLOYMENT_STATES = new Set<DeploymentState>(['WAITING', 'PENDING', 'REQUESTED', 'QUEUED', 'IN_PROGRESS']);

@Component({
  selector: 'app-environment-actions',
  imports: [UserAvatarComponent, LockTimeComponent, ButtonModule, ButtonGroupModule, TooltipModule, TagModule, RouterLink, TablerIconComponent, EnvironmentReviewersComponent],
  providers: [
    provideTablerIcons({
      IconCloudUpload,
      IconLink,
      IconLock,
      IconLockOpen,
      IconLockPlus,
      IconPencil,
      IconX,
    }),
  ],
  changeDetection: ChangeDetectionStrategy.Eager,
  templateUrl: './environment-actions.component.html',
})
export class EnvironmentActionsComponent {
  // Convert inputs to signal inputs
  readonly environment = input.required<EnvironmentDto>();
  readonly deployable = input<boolean>(false);
  readonly canViewAllEnvironments = input<boolean>(false);
  readonly timeUntilReservationExpires = input<number | undefined>(undefined);
  /** A cancellation of the latest deployment was sent and has not been answered yet. */
  readonly cancelPending = input<boolean>(false);

  // Convert outputs to signal outputs
  readonly deploy = output<Event>();
  readonly unlock = output<Event>();
  readonly extend = output<Event>();
  readonly lock = output<Event>();
  readonly cancelDeployment = output<Event>();

  // Inject required services
  private keycloakService = inject(KeycloakService);
  private permissionService = inject(PermissionService);
  private tumIdentityService = inject(TumIdentityService);

  // Convert methods to computed signals where appropriate
  readonly isLoggedIn = computed(() => this.keycloakService.isLoggedIn());
  readonly hasDeployPermissions = computed(() => this.permissionService.hasWritePermission());
  readonly hasUnlockPermissions = computed(() => this.permissionService.isAtLeastMaintainer());

  readonly isCurrentUserLocked = computed(() => {
    const currentUserGithubId = Number(this.keycloakService.getUserGithubId());
    const environmentLockedById = Number(this.environment().lockedBy?.id);
    return environmentLockedById === currentUserGithubId;
  });

  readonly canUserDeploy = computed(() => !!(this.isLoggedIn() && (!this.environment().locked || this.isCurrentUserLocked()) && this.hasDeployPermissions()));

  // Deploying requires a linked TUM identity (enforced by the Helios server as well).
  readonly tumLinkRequired = computed(() => this.tumIdentityService.linkRequired());

  // The Helios Runner needs a playbook location (environment override or project default).
  readonly playbookMissing = computed(() => !this.environment().effectivePlaybook);

  // The playbook guide is for maintainers only.
  readonly playbookGuideLink = computed(() => {
    if (!this.permissionService.isAtLeastMaintainer()) {
      return null;
    }
    const repositoryId = this.environment().repository?.id;
    return repositoryId === undefined ? null : `/repo/${repositoryId}/environment/runner-setup/playbook`;
  });

  // Cancelling a running deployment does not need a playbook location.
  private readonly canActOnDeployments = computed(() => this.canUserDeploy() && !this.tumLinkRequired());

  readonly canDeploy = computed(() => this.canActOnDeployments() && !this.playbookMissing());

  readonly canUnlockShow = computed(
    () => !!(this.isLoggedIn() && (this.environment().lockReservationWillExpireAt !== null || this.isCurrentUserLocked() || this.hasUnlockPermissions()))
  );

  readonly canUnlock = computed(() => {
    if (this.activeDeploymentBlocksUnlock()) {
      return false;
    }

    if (this.hasUnlockPermissions() || this.isCurrentUserLocked()) {
      return true;
    } else if (!this.isCurrentUserLocked() && (this.timeUntilReservationExpires() ?? -1) === 0) {
      return true;
    } else {
      return false;
    }
  });

  readonly canExtendLock = computed(() => this.isLoggedIn() && this.isCurrentUserLocked());

  readonly getLockTooltip = computed(() =>
    this.canUserDeploy() ? 'This will only lock the environment without any deployment.' : 'You do not have permission to lock this environment.'
  );

  readonly getDeployTooltip = computed(() => {
    if (!this.canUserDeploy()) {
      return 'You do not have permission to deploy to this environment.';
    }
    if (this.tumLinkRequired()) {
      return 'Link your TUM account to deploy to this environment.';
    }
    if (this.playbookMissing()) {
      return 'No Ansible playbook is configured for this environment.';
    }
    return this.environment().locked ? 'This will deploy to the server.' : 'This will lock the environment then deploy.';
  });

  readonly getUnlockToolTip = computed(() => {
    if (this.activeDeploymentBlocksUnlock()) {
      return 'Cancel the ongoing deployment before unlocking this environment.';
    }

    if (!this.canUnlock()) {
      return 'You do not have permission to unlock this environment.';
    }

    const timeLeft = this.timeUntilReservationExpires();
    const timeLeftMinutes = timeLeft !== undefined ? Math.ceil(timeLeft / 60000) : 0;

    if (this.isCurrentUserLocked() || this.hasUnlockPermissions()) {
      if (timeLeft !== undefined) {
        if (timeLeft > 0) {
          return timeLeftMinutes > 1 ? `Other users can unlock this environment in ${timeLeftMinutes} minutes` : 'Other users can unlock this environment in 1 minute';
        } else if (timeLeft === 0) {
          return 'Reservation has expired. Any user can unlock this environment.';
        }
      }
      return 'Unlock Environment';
    }

    if (timeLeft === undefined) {
      return 'You can not unlock this environment';
    } else if (timeLeft === 0) {
      return 'Reservation Expired. You can unlock this environment.';
    } else {
      return timeLeftMinutes > 1 ? `You can unlock this environment in ${timeLeftMinutes} minutes` : 'You can unlock this environment in 1 minute';
    }
  });

  /**
   * Only a Helios Runner deployment counts as running, like on the Helios server: a historical GitHub deployment left in an
   * active state is never updated again and must not hide Deploy or block Unlock.
   */
  readonly isDeploymentInProgress = computed(() => isAgentDeployment(this.environment()) && this.isActiveDeployment(this.environment().latestDeployment));

  /** The Helios server refuses to unlock while the latest Helios Runner deployment is active. */
  readonly activeDeploymentBlocksUnlock = computed(() => this.isDeploymentInProgress());

  /** A Helios Runner deployment whose cancellation is being sent or was already requested. */
  readonly isCancelling = computed(() => isAgentDeployment(this.environment()) && (this.cancelPending() || !!this.environment().latestDeployment?.cancelRequested));

  readonly canCancelDeployment = computed(() => {
    if (!this.isDeploymentInProgress() || !this.canActOnDeployments() || this.isCancelling()) {
      return false;
    }
    // Deployments are cancelled by their Helios deployment id; historical GitHub deployments cannot be cancelled.
    return isAgentDeployment(this.environment()) && isAgentCancellable(this.environment().latestDeployment);
  });

  onDeploy(event: Event) {
    this.deploy.emit(event);
  }

  onLinkTum(event: Event) {
    event.stopPropagation();
    this.tumIdentityService.link();
  }

  onUnlock(event: Event) {
    this.unlock.emit(event);
  }

  onExtend(event: Event) {
    this.extend.emit(event);
  }

  onLock(event: Event) {
    this.lock.emit(event);
  }

  onCancel(event: Event) {
    this.cancelDeployment.emit(event);
  }

  getCancelDeploymentToolTip() {
    if (this.isCancelling()) {
      return 'Cancellation requested; the Helios Runner stops the playbook shortly.';
    }
    if (!this.canCancelDeployment()) {
      return 'Cancelling deployment is not possible.';
    }
    return 'This will cancel the ongoing deployment.';
  }

  private isActiveDeployment(deployment: EnvironmentDeployment | undefined): boolean {
    return !!deployment?.state && ACTIVE_DEPLOYMENT_STATES.has(deployment.state);
  }
}
