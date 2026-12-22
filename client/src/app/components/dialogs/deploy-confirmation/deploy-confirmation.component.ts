import { Component, computed, inject, input, model, output, signal, ChangeDetectionStrategy } from '@angular/core';
import { EnvironmentDto, EnvironmentReviewersDto } from '@app/core/modules/openapi';
import { getEnvironmentReviewersOptions } from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { injectQuery } from '@tanstack/angular-query-experimental';
import { SkeletonModule } from 'primeng/skeleton';
import { DialogModule } from 'primeng/dialog';
import { NgClass } from '@angular/common';
import { PrimeTemplate } from 'primeng/api';
import { ButtonModule } from 'primeng/button';
import { provideTablerIcons, TablerIconComponent } from 'angular-tabler-icons';
import { IconAlertTriangle, IconInfoCircle, IconServer, IconCloudUpload } from 'angular-tabler-icons/icons';
import { InputText } from 'primeng/inputtext';
import { RouterLink } from '@angular/router';
import { PermissionService } from '@app/core/services/permission.service';

@Component({
  selector: 'app-deploy-confirmation',
  imports: [SkeletonModule, DialogModule, ButtonModule, NgClass, PrimeTemplate, TablerIconComponent, InputText, RouterLink],
  providers: [
    provideTablerIcons({
      IconAlertTriangle,
      IconInfoCircle,
      IconServer,
      IconCloudUpload,
    }),
  ],
  changeDetection: ChangeDetectionStrategy.Eager,
  templateUrl: './deploy-confirmation.component.html',
})
export class DeployConfirmationComponent {
  private permissionService = inject(PermissionService);

  /** Input text for the confirmation */
  repoConfirm = signal('');

  /** Two-way bind this from the parent */
  isVisible = model.required<boolean>();
  /** The environment to deploy */
  environment = input.required<EnvironmentDto>();
  /** Optional source ref shown for deploy flows that need extra context. */
  sourceRef = input<{ ref: string; type: 'branch' | 'tag' }>();
  environmentName = computed(() => (this.environment().displayName?.trim() ? this.environment().displayName : (this.environment().name ?? '')));
  /** The Helios Runner needs a playbook location (environment override or project default). */
  playbookMissing = computed(() => !this.environment().effectivePlaybook);
  /** The playbook guide is for maintainers only; everyone else is asked to contact one. */
  playbookGuideLink = computed(() => {
    const repositoryId = this.environment().repository?.id;
    if (!this.permissionService.isAtLeastMaintainer()) {
      return null;
    }
    return repositoryId === undefined ? null : `/repo/${repositoryId}/environment/runner-setup/playbook`;
  });
  environmentKind = computed(() => {
    switch (this.environment().type) {
      case 'PRODUCTION':
        return 'production';
      case 'STAGING':
        return 'staging';
      default:
        return 'test server';
    }
  });
  displaySourceRef = computed(() => this.sourceRef()?.ref?.trim() || '');

  /** Emits true if Deploy clicked, false if Cancel */
  confirmed = output<boolean>();

  // Fetch Reviewers
  query = injectQuery(() => ({
    ...getEnvironmentReviewersOptions({
      path: { environmentId: this.environment().id },
    }),
    enabled: !!this.environment().id,
    throwOnError: false,
    retry: false,
  }));

  // derived data
  reviewers = computed(() => (this.query.data() as EnvironmentReviewersDto)?.reviewers ?? []);
  hasReviewers = computed(() => this.reviewers().length > 0);
  isLoading = computed(() => this.query.isPending());
  /** The Deploy button stays disabled while loading or until the repo name is typed back exactly (non-test envs). */
  deployDisabled = computed(() => {
    if (this.isLoading() || this.playbookMissing()) {
      return true;
    }
    const nameWithOwner = this.environment().repository?.nameWithOwner;
    return this.environment().type !== 'TEST' && !!nameWithOwner && this.repoConfirm() !== nameWithOwner;
  });
  reviewersLine = computed(() => {
    if (!this.hasReviewers()) {
      return '';
    }

    return this.reviewers()
      .map(r => {
        const name = r.name || r.login;
        return r.type !== 'User' ? `${name} (Team)` : name;
      })
      .join(', ');
  });

  onRepoInput(event: Event) {
    this.repoConfirm.set((event.target as HTMLInputElement).value);
  }

  onCancel() {
    this.isVisible.update(() => false);
    this.confirmed.emit(false);
  }

  onDeploy() {
    this.isVisible.update(() => false);
    this.confirmed.emit(true);
  }

  get visible(): boolean {
    return this.isVisible();
  }

  set visible(val: boolean) {
    this.isVisible.set(val);
  }
}
