import { Component, computed, inject, input, OnInit, ChangeDetectionStrategy } from '@angular/core';
import { toObservable } from '@angular/core/rxjs-interop';
import { AbstractControl, FormBuilder, FormGroup, ReactiveFormsModule, ValidationErrors, ValidatorFn } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import {
  getAllEnabledEnvironmentsQueryKey,
  getAllEnvironmentsQueryKey,
  getEnvironmentByIdOptions,
  getEnvironmentByIdQueryKey,
  getEnvironmentsByUserLockingQueryKey,
  getGitRepoSettingsOptions,
  getWorkflowsByRepositoryIdOptions,
  updateEnvironmentMutation,
} from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { PlaybookLocationDto, WorkflowDto } from '@app/core/modules/openapi';
import { injectMutation, injectQuery, QueryClient } from '@tanstack/angular-query-experimental';
import { provideTablerIcons, TablerIconComponent } from 'angular-tabler-icons';
import { IconExclamationCircle } from 'angular-tabler-icons/icons';
import { MessageService } from 'primeng/api';
import { AutoCompleteModule } from 'primeng/autocomplete';
import { ButtonModule } from 'primeng/button';
import { CardModule } from 'primeng/card';
import { DividerModule } from 'primeng/divider';
import { InputTextModule } from 'primeng/inputtext';
import { MessageModule } from 'primeng/message';
import { MultiSelectModule } from 'primeng/multiselect';
import { SelectModule } from 'primeng/select';
import { ToggleSwitch } from 'primeng/toggleswitch';
import { PermissionService } from '@app/core/services/permission.service';

@Component({
  selector: 'app-environment-edit-form',
  imports: [
    AutoCompleteModule,
    ReactiveFormsModule,
    InputTextModule,
    CardModule,
    DividerModule,
    ButtonModule,
    MessageModule,
    MultiSelectModule,
    SelectModule,
    ToggleSwitch,
    TablerIconComponent,
    RouterLink,
  ],
  providers: [provideTablerIcons({ IconExclamationCircle })],
  changeDetection: ChangeDetectionStrategy.Eager,
  templateUrl: './environment-edit-form.component.html',
})
export class EnvironmentEditFormComponent implements OnInit {
  private formBuilder = inject(FormBuilder);
  private queryClient = inject(QueryClient);
  private router = inject(Router);
  private route = inject(ActivatedRoute);
  private messageService = inject(MessageService);
  private permissionService = inject(PermissionService);

  /** The deployment method can only be changed by maintainers (the server enforces the same rule). */
  canEditDeploymentMethod = computed(() => this.permissionService.isAtLeastMaintainer());

  repositoryId = input.required<number>();

  /** The guide explaining how to write a playbook for the Helios Runner (and set the project default). */
  playbookGuideLink = computed(() => `/repo/${this.repositoryId()}/environment/runner-setup/playbook`);

  /** The project default playbook location, shown as placeholder for the override (maintainers only, like the override). */
  settingsQuery = injectQuery(() => ({
    ...getGitRepoSettingsOptions({ path: { repositoryId: this.repositoryId() } }),
    enabled: () => !!this.repositoryId() && this.canEditDeploymentMethod(),
  }));

  projectDefaultPlaybook = computed(() => {
    const settings = this.settingsQuery.data();
    return settings?.playbookRepository && settings.playbookBranch && settings.playbookPath
      ? { repository: settings.playbookRepository, branch: settings.playbookBranch, path: settings.playbookPath }
      : undefined;
  });

  constructor() {
    // This subscription is needed, because the form is initialized before the data is fetched.
    // As soon as the data is fetched, the form is updated with the fetched data.
    //
    // We used to call effect() here, but selecting an option within NgPrime Select
    // for some reason triggers the effect to run and reset the form to the initial state.
    toObservable(this.environment).subscribe(environment => {
      if (!environment) {
        return;
      }

      this.environmentForm.patchValue({ ...environment, playbookOverride: playbookOverrideFormValue(environment.playbookOverride) });
    });
  }

  statusCheckTypes = [
    { label: 'Disabled', value: null, requiresUrl: false, info: null },
    { label: 'HTTP Status', value: 'HTTP_STATUS', requiresUrl: true, info: 'Sends a request to a URL expecting a 200 OK response.' },
    { label: 'Artemis Info', value: 'ARTEMIS_INFO', requiresUrl: true, info: 'Uses the Actuator /management/info endpoint to check health.' },
    { label: 'Push Update', value: 'PUSH_UPDATE', requiresUrl: false, info: 'This mode relies on external push signals. No polling is done.' },
  ];

  showStatusUrlField(value: string | null): boolean {
    const typeObj = this.statusCheckTypes.find(t => t.value === value);
    return !!typeObj?.requiresUrl;
  }

  getStatusCheckInfoText(value: string | null): string | null {
    const typeObj = this.statusCheckTypes.find(t => t.value === value);
    return typeObj?.info || null;
  }

  environmentId = input<number>(0); // This is the environment id
  environmentForm!: FormGroup;

  deploymentMethods = [
    { label: 'GitHub + Gateway', value: 'GITHUB' },
    { label: 'Helios Runner', value: 'AGENT' },
  ];

  environmentTypes = [
    { label: 'None', value: null },
    { label: 'Test', value: 'TEST' },
    { label: 'Staging', value: 'STAGING' },
    { label: 'Production', value: 'PRODUCTION' },
  ];

  environmentQuery = injectQuery(() => ({
    ...getEnvironmentByIdOptions({ path: { id: this.environmentId() } }),
    placeholderData: {
      id: 0,
      name: '',
      type: 'TEST' as const,
      serverUrl: '',
      deploymentWorkflowBranch: '',
      requiredPreDeploymentWorkflows: [] as WorkflowDto[],
      description: '',
      installedApps: [] as string[],
      enabled: false,
    },
  }));

  workflowsQuery = injectQuery(() => ({
    ...getWorkflowsByRepositoryIdOptions({ path: { repositoryId: this.repositoryId() } }),
    enabled: () => !!this.repositoryId(),
  }));

  activeWorkflows = computed(() =>
    (this.workflowsQuery.data() || [])
      .filter(workflow => workflow.state === 'ACTIVE')
      .sort((left, right) => (left.fileNameWithExtension || left.name).localeCompare(right.fileNameWithExtension || right.name))
  );

  mutateEnvironment = injectMutation(() => ({
    ...updateEnvironmentMutation(),
    onSuccess: () => {
      this.queryClient.invalidateQueries({ queryKey: getEnvironmentByIdQueryKey({ path: { id: this.environmentId() } }) });
      this.queryClient.invalidateQueries({ queryKey: getAllEnvironmentsQueryKey() });
      this.queryClient.invalidateQueries({ queryKey: getAllEnabledEnvironmentsQueryKey() });
      this.queryClient.invalidateQueries({ queryKey: getEnvironmentsByUserLockingQueryKey() });
      this.messageService.add({ severity: 'success', summary: 'Success', detail: 'Environment updated successfully' });
      this.redirectToEnvironmentList();
    },
    onError: error => {
      this.messageService.add({
        severity: 'error',
        summary: 'Error',
        detail: error.message || 'Failed to update environment',
      });
    },
  }));

  environment = computed(() => this.environmentQuery.data());

  ngOnInit(): void {
    const environment = this.environment();

    this.environmentForm = this.formBuilder.group(
      {
        displayName: [environment?.displayName || ''],
        type: [this.environment()?.type || 'TEST'],
        deploymentMethod: [environment?.deploymentMethod || 'GITHUB'],
        deploymentWorkflow: [environment?.deploymentWorkflow || null],
        requiredPreDeploymentWorkflows: [environment?.requiredPreDeploymentWorkflows || []],
        installedApps: [environment?.installedApps || []],
        description: [environment?.description || ''],
        serverUrl: [environment?.serverUrl || ''],
        deploymentWorkflowBranch: [environment?.deploymentWorkflowBranch || ''],
        enabled: [environment?.enabled || false],
        statusCheckType: [environment?.statusCheckType || null],
        statusUrl: [environment?.statusUrl || ''],
        lockExpirationThreshold: [environment?.lockExpirationThreshold],
        lockReservationThreshold: [environment?.lockReservationThreshold],
        playbookOverride: this.formBuilder.group(playbookOverrideFormValue(environment?.playbookOverride)),
      },
      {
        validators: [requireWorkflowWhenEnabledValidator, completePlaybookOverrideValidator],
      }
    );
  }

  /** Whether repository and path are empty, so the project default applies (the branch is prefilled with main). */
  usesProjectDefaultPlaybook(): boolean {
    return isBlankPlaybookOverride(this.environmentForm.get('playbookOverride')?.value);
  }

  useProjectDefaultPlaybook = () => {
    this.environmentForm.get('playbookOverride')?.setValue(playbookOverrideFormValue(undefined));
  };

  redirectToEnvironmentList = () => {
    this.router.navigate(['list'], { relativeTo: this.route.parent });
  };

  submitForm = () => {
    if (this.environmentForm && this.environmentForm.valid) {
      const { deploymentMethod, playbookOverride, ...rest } = this.environmentForm.value;
      // Repository and path empty clears the override, sent as all three empty; the Helios server
      // rejects any other partial location.
      const override: PlaybookLocationDto = isBlankPlaybookOverride(playbookOverride)
        ? { repository: '', branch: '', path: '' }
        : { repository: playbookOverride.repository.trim(), branch: playbookOverride.branch.trim(), path: playbookOverride.path.trim() };
      this.mutateEnvironment.mutate({
        path: { id: this.environmentId() },
        body: this.canEditDeploymentMethod() ? { ...rest, deploymentMethod, playbookOverride: override } : rest,
      });
    }
  };
}

/** Enabled GitHub environments need a deployment workflow; Helios Runner (AGENT) environments run a playbook instead. */
export const requireWorkflowWhenEnabledValidator: ValidatorFn = (control: AbstractControl): ValidationErrors | null => {
  const enabled = control.get('enabled')?.value;
  const deploymentWorkflow = control.get('deploymentWorkflow')?.value;
  const usesGitHub = control.get('deploymentMethod')?.value !== 'AGENT';

  return enabled && usesGitHub && !deploymentWorkflow ? { requireWorkflowWhenEnabled: true } : null;
};

type PlaybookOverrideFormValue = { repository: string; branch: string; path: string };

/** Without an override the branch is prefilled with main, so repository and path are enough. */
const DEFAULT_PLAYBOOK_BRANCH = 'main';

const playbookOverrideFormValue = (override: PlaybookLocationDto | undefined): PlaybookOverrideFormValue => ({
  repository: override?.repository ?? '',
  branch: override?.branch || DEFAULT_PLAYBOOK_BRANCH,
  path: override?.path ?? '',
});

/** Repository and path empty means no override, whatever the (prefilled) branch is. */
const isBlankPlaybookOverride = (value: Partial<PlaybookOverrideFormValue> | undefined): boolean => !value?.repository?.trim() && !value?.path?.trim();

/** A playbook override needs all three fields, or no repository and path (then the project default applies). */
export const completePlaybookOverrideValidator: ValidatorFn = (control: AbstractControl): ValidationErrors | null => {
  const override = control.get('playbookOverride');
  if (!override || isBlankPlaybookOverride(override.value)) {
    return null;
  }
  const filled = ['repository', 'branch', 'path'].filter(field => !!override.get(field)?.value?.trim()).length;
  return filled === 3 ? null : { incompletePlaybookOverride: true };
};
