import { provideZonelessChangeDetection } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideNoopAnimations } from '@angular/platform-browser/animations';
import { ActivatedRoute, provideRouter, Router } from '@angular/router';
import { EnvironmentDto, WorkflowDto } from '@app/core/modules/openapi';
import { client } from '@app/core/modules/openapi/client.gen';
import {
  getAllEnabledEnvironmentsQueryKey,
  getAllEnvironmentsQueryKey,
  getEnvironmentByIdQueryKey,
  getEnvironmentsByUserLockingQueryKey,
  getGitRepoSettingsQueryKey,
  getWorkflowsByRepositoryIdQueryKey,
} from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { provideQueryClient, QueryClient } from '@tanstack/angular-query-experimental';
import { PermissionService } from '@app/core/services/permission.service';
import { MessageService } from 'primeng/api';
import { EnvironmentEditFormComponent } from './environment-edit-form.component';

describe('EnvironmentEditFormComponent', () => {
  let fixture: ComponentFixture<EnvironmentEditFormComponent>;
  let queryClient: QueryClient;
  const updateEnvironment = vi.fn();
  let maintainer: boolean;
  const originalConfig = client.getConfig();
  const navigate = vi.fn();
  const addMessage = vi.fn();
  const parentRoute = {};
  const workflow = (id: number, name: string, overrides: Partial<WorkflowDto> = {}): WorkflowDto => ({
    id,
    name,
    path: `.github/workflows/${name}`,
    fileNameWithExtension: name,
    state: 'ACTIVE',
    label: 'NONE',
    ...overrides,
  });
  const deploymentWorkflow = workflow(4, 'deploy.yml');
  const environment: EnvironmentDto = {
    id: 7,
    name: 'staging',
    displayName: 'Staging server',
    type: 'STAGING',
    enabled: false,
    locked: false,
    serverUrl: 'https://staging.example.org',
    description: 'Preview changes',
    installedApps: ['Helios'],
    requiredPreDeploymentWorkflows: [],
    deploymentWorkflowBranch: 'main',
  };

  beforeEach(async () => {
    vi.clearAllMocks();
    updateEnvironment.mockImplementation(async () => new Response(JSON.stringify(environment), { headers: { 'Content-Type': 'application/json' } }));
    client.setConfig({
      baseUrl: 'http://localhost',
      fetch: async request => {
        if ((request as Request).method === 'PUT') return updateEnvironment(request);
        return new Response(JSON.stringify(environment), { headers: { 'Content-Type': 'application/json' } });
      },
    });
    maintainer = true;
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity }, mutations: { retry: false } } });
    queryClient.setQueryData(getEnvironmentByIdQueryKey({ path: { id: 7 } }), environment);
    queryClient.setQueryData(getWorkflowsByRepositoryIdQueryKey({ path: { repositoryId: 3 } }), [deploymentWorkflow]);
    queryClient.setQueryData(getGitRepoSettingsQueryKey({ path: { repositoryId: 3 } }), {
      playbookRepository: 'ls1intum/artemis-ansible',
      playbookBranch: 'main',
      playbookPath: 'playbooks/deploy.yml',
    });
    await TestBed.configureTestingModule({
      imports: [EnvironmentEditFormComponent],
      providers: [
        provideZonelessChangeDetection(),
        provideNoopAnimations(),
        provideQueryClient(queryClient),
        provideRouter([]),
        { provide: ActivatedRoute, useValue: { parent: parentRoute } },
        { provide: MessageService, useValue: { add: addMessage } },
        { provide: PermissionService, useValue: { isAtLeastMaintainer: () => maintainer } },
      ],
    }).compileComponents();
    vi.spyOn(TestBed.inject(Router), 'navigate').mockImplementation(navigate);
    fixture = TestBed.createComponent(EnvironmentEditFormComponent);
    fixture.componentRef.setInput('repositoryId', 3);
    fixture.componentRef.setInput('environmentId', 7);
    fixture.detectChanges();
    await fixture.whenStable();
  });

  afterEach(() => {
    queryClient.clear();
    client.setConfig({ baseUrl: originalConfig.baseUrl, fetch: originalConfig.fetch });
  });

  const host = () => fixture.nativeElement as HTMLElement;
  const saveButton = () => Array.from(host().querySelectorAll('button')).find(button => button.textContent?.includes('Update'))!;
  const submit = () =>
    host()
      .querySelector('form')!
      .dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));

  it('loads fetched configuration into the rendered fields', () => {
    expect((host().querySelector('#display-name') as HTMLInputElement).value).toBe('Staging server');
    expect((host().querySelector('#server-url') as HTMLInputElement).value).toBe('https://staging.example.org');
    expect((host().querySelector('#description') as HTMLInputElement).value).toBe('Preview changes');
    expect((host().querySelector('#deployment-workflow-branch') as HTMLInputElement).value).toBe('main');
    expect(saveButton().disabled).toBe(false);
  });

  it('prevents enabling an environment without a workflow and explains how to fix it', async () => {
    (host().querySelector('#enabled input') as HTMLInputElement).click();
    await fixture.whenStable();
    expect(saveButton().disabled).toBe(true);
    expect(host().textContent).toContain('Enabled environments must have a deployment workflow specified.');
    submit();
    expect(updateEnvironment).not.toHaveBeenCalled();
  });

  it('allows enabling once a deployment workflow is selected', async () => {
    (host().querySelector('#enabled input') as HTMLInputElement).click();
    await fixture.whenStable();
    (host().querySelector('#deployment-workflow [role="combobox"]') as HTMLElement).click();
    await fixture.whenStable();
    const option = Array.from(document.querySelectorAll('.p-select-option')).find(item => item.textContent?.includes('deploy.yml')) as HTMLElement;
    expect(option).toBeTruthy();
    option.click();
    await fixture.whenStable();
    expect(saveButton().disabled).toBe(false);
    expect(host().querySelector('p-message')).toBeNull();
    expect(fixture.componentInstance.environmentForm.value.deploymentWorkflow).toEqual(deploymentWorkflow);
  });

  it('allows enabling a Helios Runner environment without a deployment workflow', async () => {
    fixture.componentInstance.environmentForm.get('deploymentMethod')?.setValue('AGENT');
    (host().querySelector('#enabled input') as HTMLInputElement).click();
    await fixture.whenStable();
    expect(saveButton().disabled).toBe(false);
    expect(host().textContent).not.toContain('Enabled environments must have a deployment workflow specified.');
    submit();
    await vi.waitFor(() => expect(updateEnvironment).toHaveBeenCalled());
    expect(await (updateEnvironment.mock.calls[0][0] as Request).json()).toEqual(expect.objectContaining({ enabled: true, deploymentMethod: 'AGENT' }));
  });

  it('keeps the form valid when disabling an environment without a workflow', async () => {
    const toggle = host().querySelector('#enabled input') as HTMLInputElement;
    toggle.click();
    await fixture.whenStable();
    toggle.click();
    await fixture.whenStable();
    expect(saveButton().disabled).toBe(false);
    expect(host().querySelector('p-message')).toBeNull();
  });

  it('submits edited fields with the selected environment id', async () => {
    const displayName = host().querySelector('#display-name') as HTMLInputElement;
    displayName.value = 'Shared staging';
    displayName.dispatchEvent(new Event('input'));
    submit();
    await vi.waitFor(() => expect(updateEnvironment).toHaveBeenCalled());
    const request = updateEnvironment.mock.calls[0][0] as Request;
    expect(request.url).toBe('http://localhost/api/environments/7');
    expect(await request.json()).toEqual(expect.objectContaining({ displayName: 'Shared staging', type: 'STAGING', enabled: false, deploymentWorkflowBranch: 'main' }));
  });

  it('refreshes environment lists, announces success, and returns to the list after saving', async () => {
    const invalidate = vi.spyOn(queryClient, 'invalidateQueries').mockResolvedValue();
    submit();
    await vi.waitFor(() => expect(navigate).toHaveBeenCalled());
    for (const queryKey of [
      getEnvironmentByIdQueryKey({ path: { id: 7 } }),
      getAllEnvironmentsQueryKey(),
      getAllEnabledEnvironmentsQueryKey(),
      getEnvironmentsByUserLockingQueryKey(),
    ]) {
      expect(invalidate).toHaveBeenCalledWith({ queryKey });
    }
    expect(addMessage).toHaveBeenCalledWith({ severity: 'success', summary: 'Success', detail: 'Environment updated successfully' });
    expect(navigate).toHaveBeenCalledWith(['list'], { relativeTo: parentRoute });
  });

  it.each([
    [new Error('Permission denied'), 'Permission denied'],
    [new Error(''), 'Failed to update environment'],
  ])('reports a save failure without navigating away', async (error, detail) => {
    updateEnvironment.mockRejectedValue(error);
    submit();
    await vi.waitFor(() => expect(addMessage).toHaveBeenCalledWith({ severity: 'error', summary: 'Error', detail }));
    expect(navigate).not.toHaveBeenCalled();
  });

  it.each([
    ['HTTP_STATUS', true, 'expecting a 200 OK response'],
    ['ARTEMIS_INFO', true, '/management/info'],
    ['PUSH_UPDATE', false, 'No polling is done'],
    [null, false, null],
  ])('shows the relevant status configuration for %s', async (type, hasUrl, explanation) => {
    fixture.componentInstance.environmentForm.get('statusCheckType')!.setValue(type);
    fixture.detectChanges();
    await fixture.whenStable();
    expect(!!host().querySelector('#status-check-url')).toBe(hasUrl);
    if (explanation) expect(host().textContent).toContain(explanation);
  });

  it('offers only active workflows in filename order, falling back to the workflow name', async () => {
    queryClient.setQueryData(getWorkflowsByRepositoryIdQueryKey({ path: { repositoryId: 3 } }), [
      workflow(1, 'Zebra', { fileNameWithExtension: undefined }),
      workflow(2, 'Build', { fileNameWithExtension: 'aaa.yml' }),
      workflow(3, 'Disabled', { state: 'DISABLED_MANUALLY' }),
    ]);
    await fixture.whenStable();
    (host().querySelector('#deployment-workflow [role="combobox"]') as HTMLElement).click();
    await fixture.whenStable();
    const options = Array.from(document.querySelectorAll('.p-select-option')).map(option => option.textContent?.trim());
    expect(options).toEqual(['aaa.ymlBuild', 'ZebraZebra']);
  });

  it('updates the form when refreshed environment data arrives', async () => {
    queryClient.setQueryData(getEnvironmentByIdQueryKey({ path: { id: 7 } }), { ...environment, displayName: 'Renamed staging' });
    await fixture.whenStable();
    await vi.waitFor(() => expect((host().querySelector('#display-name') as HTMLInputElement).value).toBe('Renamed staging'));
  });

  describe('deployment method', () => {
    const optionLabels = async () => {
      (host().querySelector('#deployment-method [role="combobox"]') as HTMLElement).click();
      await fixture.whenStable();
      return Array.from(document.querySelectorAll('.p-select-option')).map(option => option.textContent?.trim());
    };

    it('shows a select with GitHub + Gateway and Helios Runner for maintainers', async () => {
      expect(host().querySelector('#deployment-method')).toBeTruthy();
      expect(await optionLabels()).toEqual(['GitHub + Gateway', 'Helios Runner']);
    });

    it('preselects the environment method, defaulting to GitHub + Gateway', () => {
      expect(fixture.componentInstance.environmentForm.value.deploymentMethod).toBe('GITHUB');
      expect(host().querySelector('#deployment-method')?.textContent).toContain('GitHub + Gateway');
    });

    it('submits the selected method', async () => {
      fixture.componentInstance.environmentForm.get('deploymentMethod')!.setValue('AGENT');
      submit();
      await vi.waitFor(() => expect(updateEnvironment).toHaveBeenCalled());
      expect(await (updateEnvironment.mock.calls[0][0] as Request).json()).toEqual(expect.objectContaining({ deploymentMethod: 'AGENT' }));
    });

    it('hides the select for non-maintainers and does not send the method', async () => {
      maintainer = false;
      fixture = TestBed.createComponent(EnvironmentEditFormComponent);
      fixture.componentRef.setInput('repositoryId', 3);
      fixture.componentRef.setInput('environmentId', 7);
      fixture.detectChanges();
      await fixture.whenStable();
      expect(host().querySelector('#deployment-method')).toBeNull();
      submit();
      await vi.waitFor(() => expect(updateEnvironment).toHaveBeenCalled());
      expect(await (updateEnvironment.mock.calls[0][0] as Request).json()).not.toHaveProperty('deploymentMethod');
    });
  });
  describe('playbook override', () => {
    const input = (id: string) => host().querySelector(`#playbook-${id}`) as HTMLInputElement | null;
    const type = (id: string, value: string) => {
      const field = input(id);
      if (!field) throw new Error(`missing #playbook-${id}`);
      field.value = value;
      field.dispatchEvent(new Event('input'));
    };
    const recreate = async (env: EnvironmentDto) => {
      queryClient.setQueryData(getEnvironmentByIdQueryKey({ path: { id: 7 } }), env);
      fixture = TestBed.createComponent(EnvironmentEditFormComponent);
      fixture.componentRef.setInput('repositoryId', 3);
      fixture.componentRef.setInput('environmentId', 7);
      fixture.detectChanges();
      await fixture.whenStable();
    };
    const sentBody = async () => {
      submit();
      await vi.waitFor(() => expect(updateEnvironment).toHaveBeenCalled());
      return (updateEnvironment.mock.calls[0][0] as Request).json();
    };

    it('shows repository, branch and path inputs below the deployment method for maintainers', () => {
      const method = host().querySelector('#deployment-method');
      expect(method).toBeTruthy();
      for (const id of ['repository', 'branch', 'path']) {
        const field = input(id);
        expect(field).toBeTruthy();
        expect((method?.compareDocumentPosition(field as Node) ?? 0) & Node.DOCUMENT_POSITION_FOLLOWING).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
      }
    });

    it('shows the project default as placeholders, prefills the branch with main and notes that the default is used', () => {
      expect(input('repository')?.placeholder).toBe('ls1intum/artemis-ansible');
      expect(input('repository')?.value).toBe('');
      expect(input('branch')?.value).toBe('main');
      expect(input('path')?.placeholder).toBe('playbooks/deploy.yml');
      expect(input('path')?.value).toBe('');
      expect(host().textContent).toContain('Uses the project default');
    });

    it('keeps the project default when saving with only the prefilled branch', async () => {
      expect(await sentBody()).toEqual(expect.objectContaining({ playbookOverride: { repository: '', branch: '', path: '' } }));
    });

    it('submits repository and path with the untouched branch main', async () => {
      type('repository', 'ls1intum/other');
      type('path', 'deploy.yaml');
      expect(await sentBody()).toEqual(expect.objectContaining({ playbookOverride: { repository: 'ls1intum/other', branch: 'main', path: 'deploy.yaml' } }));
    });

    it('blocks saving an override without a branch', async () => {
      type('repository', 'ls1intum/other');
      type('branch', '');
      type('path', 'deploy.yaml');
      await fixture.whenStable();
      expect(saveButton().disabled).toBe(true);
    });

    it('links to the playbook guide', () => {
      const link = host().querySelector('[data-testid="playbook-guide-link"]') as HTMLAnchorElement | null;
      expect(link?.getAttribute('href')).toBe('/repo/3/environment/runner-setup/playbook');
    });

    it('loads an existing override into the inputs', async () => {
      await recreate({
        ...environment,
        playbookOverride: { repository: 'ls1intum/other', branch: 'stable', path: 'deploy.yaml' },
        effectivePlaybook: { repository: 'ls1intum/other', branch: 'stable', path: 'deploy.yaml' },
        effectivePlaybookIsDefault: false,
      });
      expect(input('repository')?.value).toBe('ls1intum/other');
      expect(input('branch')?.value).toBe('stable');
      expect(input('path')?.value).toBe('deploy.yaml');
      expect(host().textContent).not.toContain('Uses the project default');
    });

    it('submits the entered override', async () => {
      type('repository', 'ls1intum/other');
      type('branch', 'stable');
      type('path', 'deploy.yaml');
      expect(await sentBody()).toEqual(expect.objectContaining({ playbookOverride: { repository: 'ls1intum/other', branch: 'stable', path: 'deploy.yaml' } }));
    });

    it('"Use project default" clears the override and submits empty strings', async () => {
      await recreate({ ...environment, playbookOverride: { repository: 'ls1intum/other', branch: 'stable', path: 'deploy.yaml' } });
      const reset = host().querySelector('[data-testid="playbook-use-default"]') as HTMLElement | null;
      expect(reset).toBeTruthy();
      reset?.querySelector('button')?.click();
      await fixture.whenStable();
      expect(input('repository')?.value).toBe('');
      expect(input('branch')?.value).toBe('main');
      expect(input('path')?.value).toBe('');
      expect(await sentBody()).toEqual(expect.objectContaining({ playbookOverride: { repository: '', branch: '', path: '' } }));
    });

    it('blocks saving a partially filled override', async () => {
      type('repository', 'ls1intum/other');
      await fixture.whenStable();
      expect(saveButton().disabled).toBe(true);
      expect(host().textContent).toContain('Fill in repository, branch and path, or leave repository and path empty to use the project default.');
      expect(host().textContent).not.toContain('Enabled environments must have a deployment workflow specified.');
    });

    it('hides the inputs for non-maintainers and does not send the override', async () => {
      maintainer = false;
      await recreate(environment);
      expect(input('repository')).toBeNull();
      expect(await sentBody()).not.toHaveProperty('playbookOverride');
    });
  });
});
