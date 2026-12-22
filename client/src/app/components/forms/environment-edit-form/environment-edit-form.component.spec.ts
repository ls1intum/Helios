import { provideZonelessChangeDetection } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideNoopAnimations } from '@angular/platform-browser/animations';
import { ActivatedRoute, provideRouter, Router } from '@angular/router';
import { EnvironmentDto } from '@app/core/modules/openapi';
import { client } from '@app/core/modules/openapi/client.gen';
import {
  getAllEnabledEnvironmentsQueryKey,
  getAllEnvironmentsQueryKey,
  getEnvironmentByIdQueryKey,
  getEnvironmentsByUserLockingQueryKey,
  getGitRepoSettingsQueryKey,
} from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { provideQueryClient, QueryClient } from '@tanstack/angular-query-experimental';
import { MessageService } from 'primeng/api';
import { EnvironmentEditFormComponent } from './environment-edit-form.component';

describe('EnvironmentEditFormComponent', () => {
  let fixture: ComponentFixture<EnvironmentEditFormComponent>;
  let queryClient: QueryClient;
  const updateEnvironment = vi.fn();
  const originalConfig = client.getConfig();
  const navigate = vi.fn();
  const addMessage = vi.fn();
  const parentRoute = {};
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
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity }, mutations: { retry: false } } });
    queryClient.setQueryData(getEnvironmentByIdQueryKey({ path: { id: 7 } }), environment);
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
    expect(saveButton().disabled).toBe(false);
  });

  it('should allow enabling an environment without asking for a deployment workflow', async () => {
    (host().querySelector('#enabled input') as HTMLInputElement).click();
    await fixture.whenStable();
    expect(saveButton().disabled).toBe(false);
    expect(host().querySelector('p-message')).toBeNull();
    submit();
    await vi.waitFor(() => expect(updateEnvironment).toHaveBeenCalled());
    expect(await (updateEnvironment.mock.calls[0][0] as Request).json()).toEqual(expect.objectContaining({ enabled: true }));
  });

  it('submits edited fields with the selected environment id', async () => {
    const displayName = host().querySelector('#display-name') as HTMLInputElement;
    displayName.value = 'Shared staging';
    displayName.dispatchEvent(new Event('input'));
    submit();
    await vi.waitFor(() => expect(updateEnvironment).toHaveBeenCalled());
    const request = updateEnvironment.mock.calls[0][0] as Request;
    expect(request.url).toBe('http://localhost/api/environments/7');
    expect(await request.json()).toEqual(expect.objectContaining({ displayName: 'Shared staging', type: 'STAGING', enabled: false }));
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

  it('updates the form when refreshed environment data arrives', async () => {
    queryClient.setQueryData(getEnvironmentByIdQueryKey({ path: { id: 7 } }), { ...environment, displayName: 'Renamed staging' });
    await fixture.whenStable();
    await vi.waitFor(() => expect((host().querySelector('#display-name') as HTMLInputElement).value).toBe('Renamed staging'));
  });

  it('should offer neither a deployment method nor deployment workflow fields', () => {
    for (const id of ['deployment-method', 'deployment-workflow', 'required-pre-deployment-workflows', 'deployment-workflow-branch']) {
      expect(host().querySelector(`#${id}`)).toBeNull();
    }
    expect(host().textContent).not.toContain('GitHub + Gateway');
  });

  it('should not send the deployment method', async () => {
    submit();
    await vi.waitFor(() => expect(updateEnvironment).toHaveBeenCalled());
    expect(await (updateEnvironment.mock.calls[0][0] as Request).json()).not.toHaveProperty('deploymentMethod');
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

    it('should show repository, branch and path inputs', () => {
      for (const id of ['repository', 'branch', 'path']) {
        expect(input(id)).toBeTruthy();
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
    });
  });
});
