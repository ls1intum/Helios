import { provideZonelessChangeDetection, signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideNoopAnimations } from '@angular/platform-browser/animations';
import { provideRouter } from '@angular/router';
import { EnvironmentDto } from '@app/core/modules/openapi';
import { client } from '@app/core/modules/openapi/client.gen';
import { getAllEnabledEnvironmentsQueryKey, getAllEnvironmentsQueryKey, getEnvironmentReviewersQueryKey } from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { DateService } from '@app/core/services/date.service';
import { KeycloakService } from '@app/core/services/keycloak/keycloak.service';
import { PermissionService } from '@app/core/services/permission.service';
import { RepositoryService } from '@app/core/services/repository.service';
import { provideQueryClient, QueryClient } from '@tanstack/angular-query-experimental';
import { ConfirmationService, MessageService } from 'primeng/api';
import { EnvironmentListViewComponent } from './environment-list-view.component';

describe('EnvironmentListViewComponent', () => {
  let fixture: ComponentFixture<EnvironmentListViewComponent>;
  let queryClient: QueryClient;
  const admin = signal(false);
  const environment = (id: number, name: string, overrides: Partial<EnvironmentDto> = {}): EnvironmentDto => ({
    id,
    name,
    enabled: true,
    locked: false,
    type: 'TEST',
    ...overrides,
  });
  const environments: EnvironmentDto[] = [
    environment(1, 'test-alpha', { displayName: 'Shared Test', installedApps: ['Artemis'] }),
    environment(2, 'staging-beta', { type: 'STAGING', locked: true }),
    environment(3, 'production-gamma', { type: 'PRODUCTION' }),
  ];

  beforeEach(async () => {
    admin.set(false);
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } });
    for (const id of [1, 2, 3, 4]) queryClient.setQueryData(getEnvironmentReviewersQueryKey({ path: { environmentId: id } }), { reviewers: [] });
    queryClient.setQueryData(getAllEnabledEnvironmentsQueryKey(), environments);
    queryClient.setQueryData(getAllEnvironmentsQueryKey(), [...environments, environment(4, 'disabled-delta', { enabled: false })]);
    await TestBed.configureTestingModule({
      imports: [EnvironmentListViewComponent],
      providers: [
        provideZonelessChangeDetection(),
        provideNoopAnimations(),
        provideRouter([]),
        provideQueryClient(queryClient),
        ConfirmationService,
        MessageService,
        { provide: KeycloakService, useValue: { isLoggedIn: () => true, getUserGithubId: () => '10', getPreferredUsername: () => 'alice', isCurrentUser: () => false } },
        { provide: PermissionService, useValue: { isAdmin: () => admin(), isAtLeastMaintainer: () => admin(), hasWritePermission: () => true } },
        { provide: DateService, useValue: { formatDate: () => 'Formatted date' } },
      ],
    }).compileComponents();
    fixture = TestBed.createComponent(EnvironmentListViewComponent);
    fixture.detectChanges();
    await fixture.whenStable();
  });

  afterEach(() => queryClient.clear());

  const host = () => fixture.nativeElement as HTMLElement;
  const names = () => Array.from(host().querySelectorAll('app-environment-accordion')).map(element => element.querySelector('p-accordion-header p-button')?.textContent?.trim());
  async function search(value: string) {
    const input = host().querySelector('input[placeholder="Search environments or installed apps"]') as HTMLInputElement;
    input.value = value;
    input.dispatchEvent(new Event('input'));
    await fixture.whenStable();
  }
  async function selectFilter(label: string) {
    const filterButton = host().querySelector('i-tabler[name="filter-plus"], i-tabler[name="filter"]')!.closest('button')!;
    filterButton.click();
    await fixture.whenStable();
    const button = Array.from(document.querySelectorAll('.p-popover button')).find(element => element.textContent?.trim() === label) as HTMLButtonElement;
    expect(button).toBeTruthy();
    button.click();
    await fixture.whenStable();
  }

  it('groups and renders enabled environments in test, staging, then production order', () => {
    expect(names()).toEqual(['Shared Test', 'staging-beta', 'production-gamma']);
    expect(host().textContent).toContain('Go to Environments');
    expect(host().textContent).not.toContain('disabled-delta');
  });

  it.each([
    ['ALPHA', ['Shared Test']],
    ['shared', ['Shared Test']],
    ['ARTEMIS', ['Shared Test']],
    ['gamma', ['production-gamma']],
  ])('filters rendered environments by case-insensitive name, display name, or app: %s', async (term, expected) => {
    await search(term);
    expect(names()).toEqual(expected);
  });

  it('restores every enabled environment when the search is cleared', async () => {
    await search('alpha');
    await search('');
    expect(names()).toHaveLength(3);
  });

  it('explains when no environments match the search', async () => {
    await search('does-not-exist');
    expect(names()).toEqual([]);
    expect(host().textContent).toContain('No environments found for the search criteria');
  });

  it('filters out locks held by other users through the availability popover', async () => {
    await selectFilter('Available Only');
    expect(names()).toEqual(['Shared Test', 'production-gamma']);
    expect(host().querySelector('i-tabler[name="filter"]')).toBeTruthy();
    await selectFilter('All Environments');
    expect(names()).toHaveLength(3);
    expect(host().querySelector('i-tabler[name="filter-plus"]')).toBeTruthy();
  });

  it('combines environment type and availability filters', async () => {
    await selectFilter('Staging');
    expect(names()).toEqual(['staging-beta']);
    await selectFilter('Available Only');
    expect(names()).toEqual([]);
    expect(host().textContent).toContain('No available staging environments found.');
  });

  it('shows the type-specific empty state and restores all types', async () => {
    queryClient.setQueryData(
      getAllEnabledEnvironmentsQueryKey(),
      environments.filter(item => item.type !== 'PRODUCTION')
    );
    await selectFilter('Production');
    expect(host().textContent).toContain('No production environments found.');
    await selectFilter('All Types');
    expect(names()).toEqual(['Shared Test', 'staging-beta']);
  });

  it('keeps the current user’s locked environment visible despite search and type filters', async () => {
    queryClient.setQueryData(getAllEnabledEnvironmentsQueryKey(), [
      ...environments,
      environment(4, 'my-locked-server', { locked: true, type: 'STAGING', lockedBy: { id: 10, login: 'alice', name: 'Alice', avatarUrl: '', htmlUrl: '' } }),
    ]);
    await selectFilter('Production');
    await selectFilter('Available Only');
    await search('no-match');
    expect(names()).toEqual(['my-locked-server']);
    expect(host().textContent).toContain('Locked by you');
    expect(host().querySelector('.ring-2.ring-blue-500')).toBeTruthy();
  });

  it('shows the initial empty state when the server returns no environments', async () => {
    queryClient.setQueryData(getAllEnabledEnvironmentsQueryKey(), []);
    await vi.waitFor(() => expect(host().textContent).toContain('No environments found. Create a new environment to get started.'));
  });

  it('explains when every environment is locked', async () => {
    queryClient.setQueryData(getAllEnabledEnvironmentsQueryKey(), [environments[1]]);
    await selectFilter('Available Only');
    expect(host().textContent).toContain('No available (unlocked) environments found.');
  });

  it('loads disabled environments only in the editable administrator view', async () => {
    admin.set(true);
    fixture.componentRef.setInput('editable', true);
    fixture.detectChanges();
    await fixture.whenStable();
    await vi.waitFor(() => expect(names()).toContain('disabled-delta'));
    expect(host().textContent).toContain('Disabled');
    expect(host().textContent).toContain('Manage Environments');
  });

  it('hides the list navigation link when embedded in the environment management page', async () => {
    fixture.componentRef.setInput('hideLinkToList', true);
    fixture.detectChanges();
    await fixture.whenStable();
    expect(host().textContent).not.toContain('Go to Environments');
    expect(host().textContent).not.toContain('Sync Environments');
    admin.set(true);
    fixture.detectChanges();
    await fixture.whenStable();
    expect(host().textContent).toContain('Sync Environments');
  });

  describe('Setup Helios Runner', () => {
    const setupButton = () => Array.from(host().querySelectorAll('button')).find(element => element.textContent?.includes('Setup Helios Runner'));

    beforeEach(async () => {
      TestBed.inject(RepositoryService).currentRepositoryId.set(3);
      fixture.componentRef.setInput('hideLinkToList', true);
      fixture.detectChanges();
      await fixture.whenStable();
    });

    it('is hidden for users below maintainer', () => {
      expect(setupButton()).toBeUndefined();
    });

    it('is shown to maintainers next to Sync Environments and opens the choice dialog', async () => {
      admin.set(true);
      fixture.detectChanges();
      await fixture.whenStable();
      const button = setupButton();
      expect(button).toBeTruthy();
      expect(document.querySelector('[data-testid="runner-setup-vm"]')).toBeNull();

      button?.click();
      await fixture.whenStable();

      expect(document.querySelector('[data-testid="runner-setup-vm"]')).toBeTruthy();
      expect(document.querySelector('[data-testid="runner-setup-playbook"]')).toBeTruthy();
    });
  });

  describe('cancelDeployment', () => {
    const agentEnvironment = (overrides: Partial<EnvironmentDto> = {}) =>
      environment(5, 'agent-env', {
        latestDeployment: { id: 42, type: 'HELIOS', agentDeployment: true, state: 'IN_PROGRESS' },
        ...overrides,
      });

    function confirmAndCapture(env: EnvironmentDto) {
      const component = fixture.componentInstance;
      const mutate = vi.spyOn(component.cancelDeploymentMutation, 'mutate').mockImplementation(() => undefined);
      vi.spyOn(TestBed.inject(ConfirmationService), 'confirm').mockImplementation(options => {
        options.accept?.();
        return TestBed.inject(ConfirmationService);
      });
      component.cancelDeployment(env);
      return mutate;
    }

    it('sends heliosDeploymentId for agent deployments', () => {
      const mutate = confirmAndCapture(agentEnvironment());
      expect(mutate).toHaveBeenCalledWith({ body: { heliosDeploymentId: 42 } });
    });

    it('should refuse to cancel a historical GitHub deployment', () => {
      const add = vi.spyOn(TestBed.inject(MessageService), 'add');
      const mutate = confirmAndCapture(
        environment(6, 'gh-env', {
          latestDeployment: { id: 1, type: 'HELIOS', agentDeployment: false, state: 'IN_PROGRESS', workflowRunHtmlUrl: 'https://github.com/org/repo/actions/runs/777' },
        })
      );
      expect(mutate).not.toHaveBeenCalled();
      expect(add).toHaveBeenCalledWith(expect.objectContaining({ severity: 'error' }));
    });

    describe('pending state', () => {
      let resolveCancel: (response: Response) => void;
      let fetchMock: ReturnType<typeof vi.fn>;
      const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

      beforeEach(() => {
        fetchMock = vi.fn(async (request: Request) => {
          if (request.url.endsWith('/api/deployments/cancel')) {
            return new Promise<Response>(resolve => (resolveCancel = resolve));
          }
          // The refetch after a successful cancel: the server now reports the requested cancellation.
          return json([agentEnvironment({ latestDeployment: { id: 42, type: 'HELIOS', agentDeployment: true, state: 'IN_PROGRESS', cancelRequested: true } })]);
        });
        client.setConfig({ baseUrl: 'http://localhost', fetch: fetchMock as unknown as typeof fetch });
        vi.spyOn(TestBed.inject(ConfirmationService), 'confirm').mockImplementation(options => {
          options.accept?.();
          return TestBed.inject(ConfirmationService);
        });
      });

      afterEach(() => client.setConfig({ fetch: undefined as unknown as typeof fetch }));

      async function settle() {
        await vi.waitFor(() => expect(fixture.componentInstance.cancelDeploymentMutation.isPending()).toBe(false));
        await fixture.whenStable();
      }

      it('marks the deployment as cancelling while the request is pending', async () => {
        const component = fixture.componentInstance;
        component.cancelDeployment(agentEnvironment());

        expect(component.isCancelPending(agentEnvironment())).toBe(true);
        await vi.waitFor(() => expect(fetchMock).toHaveBeenCalled());
      });

      it('clears the pending state when the request fails', async () => {
        const component = fixture.componentInstance;
        component.cancelDeployment(agentEnvironment());
        await vi.waitFor(() => expect(fetchMock).toHaveBeenCalled());

        resolveCancel(json({ message: 'boom' }, 500));
        await settle();

        expect(component.isCancelPending(agentEnvironment())).toBe(false);
      });

      it('requests the cancellation, refetches the environments and reports it', async () => {
        const component = fixture.componentInstance;
        const add = vi.spyOn(TestBed.inject(MessageService), 'add');
        component.cancelDeployment(agentEnvironment());
        await vi.waitFor(() => expect(fetchMock).toHaveBeenCalled());

        resolveCancel(json('Deployment cancellation requested successfully'));
        await vi.waitFor(() => expect(component.isCancelPending(agentEnvironment())).toBe(false));

        expect(add).toHaveBeenCalledWith({ severity: 'success', summary: 'Cancellation requested', detail: 'The Helios Runner stops the deployment within a few seconds.' });
        expect(component.environmentQuery.data()?.[0].latestDeployment?.cancelRequested).toBe(true);
      });
    });
  });
});
