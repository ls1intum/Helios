import { provideZonelessChangeDetection } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideNoopAnimations } from '@angular/platform-browser/animations';
import { provideRouter } from '@angular/router';
import { EnvironmentDto, GitRepoSettingsDto } from '@app/core/modules/openapi';
import { client } from '@app/core/modules/openapi/client.gen';
import { getAllEnvironmentsQueryKey, getGitRepoSettingsQueryKey, getRepositoryByIdQueryKey } from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { PermissionService } from '@app/core/services/permission.service';
import { provideQueryClient, QueryClient } from '@tanstack/angular-query-experimental';
import { MessageService } from 'primeng/api';
import { RunnerSetupPlaybookComponent } from './runner-setup-playbook.component';

describe('RunnerSetupPlaybookComponent', () => {
  let fixture: ComponentFixture<RunnerSetupPlaybookComponent>;
  let queryClient: QueryClient;
  const updateSettings = vi.fn();
  const addMessage = vi.fn();
  const originalConfig = client.getConfig();
  let admin: boolean;
  const settings: GitRepoSettingsDto = {
    lockExpirationThreshold: 60,
    playbookRepository: 'example-org/deployment',
    playbookBranch: 'main',
    playbookPath: 'playbooks/deploy.yml',
  };
  const environments: EnvironmentDto[] = [
    {
      id: 1,
      name: 'test1.example.org',
      effectivePlaybook: { repository: 'example-org/deployment', branch: 'main', path: 'playbooks/deploy.yml' },
      effectivePlaybookIsDefault: true,
    },
    {
      id: 2,
      name: 'staging.example.org',
      displayName: 'Staging',
      playbookOverride: { repository: 'example-org/staging-deployment', branch: 'release', path: 'staging.yml' },
      effectivePlaybook: { repository: 'example-org/staging-deployment', branch: 'release', path: 'staging.yml' },
      effectivePlaybookIsDefault: false,
    },
    { id: 3, name: 'preview.example.org' },
  ];

  beforeEach(async () => {
    vi.clearAllMocks();
    admin = true;
    updateSettings.mockImplementation(async () => new Response(JSON.stringify(settings), { headers: { 'Content-Type': 'application/json' } }));
    client.setConfig({
      baseUrl: 'http://localhost',
      fetch: async request => {
        if ((request as Request).method === 'PUT') return updateSettings(request);
        // Refetches after saving.
        const body = (request as Request).url.includes('/api/environments') ? environments : settings;
        return new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } });
      },
    });
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity }, mutations: { retry: false } } });
    queryClient.setQueryData(getGitRepoSettingsQueryKey({ path: { repositoryId: 3 } }), settings);
    queryClient.setQueryData(getAllEnvironmentsQueryKey(), environments);
    queryClient.setQueryData(getRepositoryByIdQueryKey({ path: { id: 3 } }), { id: 3, name: 'Example', nameWithOwner: 'example-org/example' });
    await TestBed.configureTestingModule({
      imports: [RunnerSetupPlaybookComponent],
      providers: [
        provideZonelessChangeDetection(),
        provideNoopAnimations(),
        provideRouter([]),
        provideQueryClient(queryClient),
        { provide: MessageService, useValue: { add: addMessage } },
        { provide: PermissionService, useValue: { isAdmin: () => admin, isAtLeastMaintainer: () => true } },
      ],
    }).compileComponents();
    fixture = TestBed.createComponent(RunnerSetupPlaybookComponent);
    fixture.componentRef.setInput('repositoryId', 3);
    fixture.detectChanges();
    await fixture.whenStable();
  });

  afterEach(() => {
    queryClient.clear();
    client.setConfig({ baseUrl: originalConfig.baseUrl, fetch: originalConfig.fetch });
  });

  const host = () => fixture.nativeElement as HTMLElement;
  const input = (id: string) => host().querySelector(`#${id}`) as HTMLInputElement;
  const saveButton = () => host().querySelector('[data-testid="playbook-default-save"] button') as HTMLButtonElement;
  async function type(id: string, value: string) {
    const element = input(id);
    element.value = value;
    element.dispatchEvent(new Event('input'));
    await fixture.whenStable();
  }
  async function recreate() {
    fixture = TestBed.createComponent(RunnerSetupPlaybookComponent);
    fixture.componentRef.setInput('repositoryId', 3);
    fixture.detectChanges();
    await fixture.whenStable();
  }
  const row = (environmentId: number) => host().querySelector(`[data-testid="playbook-environment-${environmentId}"]`) as HTMLElement;

  it('explains what a playbook receives', () => {
    expect(host().textContent).toContain('artifact_ref');
    expect(host().textContent).toContain('--limit');
    expect(host().textContent).toContain('requirements.yml');
  });

  it('fills the form with the project default', () => {
    expect(input('playbook-default-repository').value).toBe('example-org/deployment');
    expect(input('playbook-default-branch').value).toBe('main');
    expect(input('playbook-default-path').value).toBe('playbooks/deploy.yml');
  });

  it('saves the project default with exactly the three playbook fields', async () => {
    await type('playbook-default-repository', ' example-org/other ');
    await type('playbook-default-path', 'deploy/site.yml');
    saveButton().click();
    await vi.waitFor(() => expect(updateSettings).toHaveBeenCalledTimes(1));
    const request = updateSettings.mock.calls[0][0] as Request;
    expect(request.url).toBe('http://localhost/api/settings/3/settings');
    expect(await request.json()).toEqual({ playbookRepository: 'example-org/other', playbookBranch: 'main', playbookPath: 'deploy/site.yml' });
    await vi.waitFor(() => expect(addMessage).toHaveBeenCalledWith(expect.objectContaining({ severity: 'success' })));
  });

  it('clears the project default when all three fields are empty', async () => {
    await type('playbook-default-repository', '');
    await type('playbook-default-branch', '');
    await type('playbook-default-path', '');
    saveButton().click();
    await vi.waitFor(() => expect(updateSettings).toHaveBeenCalledTimes(1));
    expect(await (updateSettings.mock.calls[0][0] as Request).json()).toEqual({ playbookRepository: '', playbookBranch: '', playbookPath: '' });
  });

  it('clears the project default when repository and path are emptied and the branch is untouched', async () => {
    await type('playbook-default-repository', '');
    await type('playbook-default-path', '');
    saveButton().click();
    await vi.waitFor(() => expect(updateSettings).toHaveBeenCalledTimes(1));
    expect(await (updateSettings.mock.calls[0][0] as Request).json()).toEqual({ playbookRepository: '', playbookBranch: '', playbookPath: '' });
  });

  describe('without a project default', () => {
    beforeEach(async () => {
      queryClient.setQueryData(getGitRepoSettingsQueryKey({ path: { repositoryId: 3 } }), { lockExpirationThreshold: 60 });
      await recreate();
    });

    it('prefills the branch with main and has nothing to save', () => {
      expect(input('playbook-default-repository').value).toBe('');
      expect(input('playbook-default-branch').value).toBe('main');
      expect(input('playbook-default-path').value).toBe('');
      expect(saveButton().disabled).toBe(true);
      expect(host().textContent).not.toContain('Fill in repository, branch and path');
    });

    it('saves repository and path with the untouched branch main', async () => {
      await type('playbook-default-repository', 'example-org/deployment');
      await type('playbook-default-path', 'playbooks/deploy.yml');
      saveButton().click();
      await vi.waitFor(() => expect(updateSettings).toHaveBeenCalledTimes(1));
      expect(await (updateSettings.mock.calls[0][0] as Request).json()).toEqual({
        playbookRepository: 'example-org/deployment',
        playbookBranch: 'main',
        playbookPath: 'playbooks/deploy.yml',
      });
    });
  });

  it('blocks saving a partial location', async () => {
    await type('playbook-default-branch', '');
    expect(saveButton().disabled).toBe(true);
    expect(host().textContent).toContain('Fill in repository, branch and path');
  });

  it('lists environments with their effective location and its source', () => {
    expect(row(1).textContent).toContain('test1.example.org');
    expect(row(1).textContent).toContain('example-org/deployment');
    expect(row(1).textContent).toContain('playbooks/deploy.yml');
    expect(row(1).textContent).toContain('Project default');

    expect(row(2).textContent).toContain('Staging');
    expect(row(2).textContent).toContain('example-org/staging-deployment');
    expect(row(2).textContent).toContain('release');
    expect(row(2).textContent).toContain('Override');

    expect(row(3).textContent).toContain('Not set');
    expect(row(1).querySelector('a[href="/repo/3/environment/1/edit"]')).toBeTruthy();
    expect(host().querySelector('[data-testid="playbook-override-note"]')?.textContent).toContain('is set on its edit page');
  });

  it('should not show a deployment method column', () => {
    const headers = Array.from(host().querySelectorAll('th')).map(th => th.textContent?.trim());
    expect(headers).not.toContain('Deployment Method');
    expect(host().textContent).not.toContain('GitHub + Gateway');
  });

  it('does not send non-admins to the admin-only environment edit page', async () => {
    admin = false;
    await recreate();
    expect(host().querySelector('a[href$="/edit"]')).toBeNull();
    expect(host().textContent).not.toContain('edit page');
    expect(host().querySelector('[data-testid="playbook-override-note"]')?.textContent).toContain('An admin can set');
  });
});
