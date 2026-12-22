import { DatePipe } from '@angular/common';
import { provideZonelessChangeDetection } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideNoopAnimations } from '@angular/platform-browser/animations';
import { EnvironmentDeployment, EnvironmentDto } from '@app/core/modules/openapi';
import { KeycloakService } from '@app/core/services/keycloak/keycloak.service';
import { PermissionService } from '@app/core/services/permission.service';
import { client } from '@app/core/modules/openapi/client.gen';
import { provideQueryClient, QueryClient } from '@tanstack/angular-query-experimental';
import { provideRouter } from '@angular/router';
import { vi } from 'vitest';
import { EnvironmentActionsComponent } from './environment-actions.component';

describe('EnvironmentActionsComponent', () => {
  let fixture: ComponentFixture<EnvironmentActionsComponent>;
  let component: EnvironmentActionsComponent;
  let currentGithubId: string;
  let isMaintainer: boolean;
  let fetchMock: ReturnType<typeof vi.fn>;
  let queryClient: QueryClient;
  let linkIdentityProvider: ReturnType<typeof vi.fn>;

  /** Answers GET /api/user-permissions/tum like the Helios server would. */
  function tumStatus(body: { required: boolean; linked: boolean; idpAlias: string }) {
    fetchMock.mockImplementation(async () => new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } }));
  }

  beforeEach(async () => {
    currentGithubId = '1';
    isMaintainer = false;
    fetchMock = vi.fn();
    tumStatus({ required: true, linked: true, idpAlias: 'tum' });
    client.setConfig({ baseUrl: 'http://localhost', fetch: fetchMock as unknown as typeof fetch });
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    linkIdentityProvider = vi.fn();

    await TestBed.configureTestingModule({
      imports: [EnvironmentActionsComponent],
      providers: [
        provideZonelessChangeDetection(),
        provideNoopAnimations(),
        provideQueryClient(queryClient),
        {
          provide: KeycloakService,
          useValue: {
            isLoggedIn: () => true,
            getUserGithubId: () => currentGithubId,
            linkIdentityProvider,
          },
        },
        {
          provide: PermissionService,
          useValue: {
            hasWritePermission: () => true,
            isAtLeastMaintainer: () => isMaintainer,
          },
        },
      ],
    })
      .overrideComponent(EnvironmentActionsComponent, {
        set: { template: '' },
      })
      .compileComponents();

    fixture = TestBed.createComponent(EnvironmentActionsComponent);
    component = fixture.componentInstance;
  });

  afterEach(() => {
    queryClient.clear();
    client.setConfig({ fetch: undefined as unknown as typeof fetch });
    TestBed.resetTestingModule();
  });

  const deployment = (state: NonNullable<EnvironmentDeployment['state']>, overrides: Partial<EnvironmentDeployment> = {}): EnvironmentDeployment => ({
    id: 1,
    state,
    type: 'HELIOS',
    agentDeployment: true,
    statusUpdatedAt: new Date().toISOString(),
    ...overrides,
  });

  const environment = (latestDeployment?: EnvironmentDeployment, overrides: Partial<EnvironmentDto> = {}): EnvironmentDto => ({
    id: 1,
    name: 'test-server-1',
    locked: true,
    enabled: true,
    type: 'TEST',
    lockedBy: {
      id: 1,
      login: 'test-user',
      avatarUrl: '',
      name: 'Test User',
      htmlUrl: '',
    },
    lockedAt: new Date().toISOString(),
    latestDeployment,
    ...overrides,
  });

  const repository = { id: 5, name: 'Artemis', nameWithOwner: 'ls1intum/Artemis', htmlUrl: '', updatedAt: '2026-12-01T00:00:00Z' };
  const playbook = { repository: 'ls1intum/artemis-ansible', branch: 'main', path: 'playbooks/deploy.yml' };

  function setEnvironment(latestDeployment?: EnvironmentDeployment, overrides: Partial<EnvironmentDto> = {}) {
    fixture.componentRef.setInput('environment', environment(latestDeployment, overrides));
    fixture.componentRef.setInput('deployable', true);
    fixture.componentRef.setInput('canViewAllEnvironments', false);
    fixture.componentRef.setInput('timeUntilReservationExpires', undefined);
    fixture.detectChanges();
  }

  it.each(['WAITING', 'PENDING', 'REQUESTED', 'QUEUED', 'IN_PROGRESS'] as const)('disables unlock while deployment state is %s', state => {
    setEnvironment(deployment(state));

    expect(component.isDeploymentInProgress()).toBe(true);
    expect(component.canUnlock()).toBe(false);
    expect(component.getUnlockToolTip()).toBe('Cancel the ongoing deployment before unlocking this environment.');
  });

  it('should offer cancel for an active Helios Runner deployment', () => {
    setEnvironment(deployment('IN_PROGRESS'));

    expect(component.canCancelDeployment()).toBe(true);
    expect(component.getCancelDeploymentToolTip()).toBe('This will cancel the ongoing deployment.');
  });

  // A Helios deployment awaiting approval (WAITING on the server) arrives as REQUESTED.
  it.each(['REQUESTED', 'QUEUED', 'IN_PROGRESS'] as const)('should offer cancel for a %s Helios Runner deployment', state => {
    setEnvironment(deployment(state));

    expect(component.canCancelDeployment()).toBe(true);
  });

  it.each([
    ['dispatched to a GitHub workflow', { agentDeployment: false, workflowRunHtmlUrl: 'https://github.com/ls1intum/Helios/actions/runs/1' }],
    ['ingested from GitHub', { type: 'GITHUB', agentDeployment: false }],
    ['not marked as a Helios Runner deployment by the server', { agentDeployment: false }],
  ] as const)('should not offer cancel for a historical deployment %s', (_, historical) => {
    setEnvironment(deployment('IN_PROGRESS', historical));

    expect(component.canCancelDeployment()).toBe(false);
  });

  it('does not offer cancel for a Helios Runner deployment that is not cancellable', () => {
    setEnvironment(deployment('PENDING'));

    expect(component.canCancelDeployment()).toBe(false);
  });

  describe('requested cancellation', () => {
    const agentRunning = (overrides: Partial<EnvironmentDeployment> = {}) => deployment('IN_PROGRESS', overrides);

    it('disables cancel once the server reports a requested cancellation', () => {
      setEnvironment(agentRunning({ cancelRequested: true }));

      expect(component.isCancelling()).toBe(true);
      expect(component.canCancelDeployment()).toBe(false);
      expect(component.getCancelDeploymentToolTip()).toBe('Cancellation requested; the Helios Runner stops the playbook shortly.');
    });

    it('disables cancel while the cancellation request is pending', () => {
      setEnvironment(agentRunning({ cancelRequested: false }));
      fixture.componentRef.setInput('cancelPending', true);

      expect(component.canCancelDeployment()).toBe(false);
      expect(component.getCancelDeploymentToolTip()).toBe('Cancellation requested; the Helios Runner stops the playbook shortly.');
    });

    it('enables cancel again when the pending request failed', () => {
      setEnvironment(agentRunning());
      fixture.componentRef.setInput('cancelPending', true);
      expect(component.canCancelDeployment()).toBe(false);

      fixture.componentRef.setInput('cancelPending', false);

      expect(component.canCancelDeployment()).toBe(true);
      expect(component.getCancelDeploymentToolTip()).toBe('This will cancel the ongoing deployment.');
    });

    it('should not mark a historical GitHub deployment as cancelling', () => {
      setEnvironment(deployment('IN_PROGRESS', { cancelRequested: true, agentDeployment: false, workflowRunHtmlUrl: 'https://github.com/ls1intum/Helios/actions/runs/1' }));
      fixture.componentRef.setInput('cancelPending', true);

      expect(component.isCancelling()).toBe(false);
      expect(component.canCancelDeployment()).toBe(false);
    });
  });

  it.each([
    ['ingested from GitHub', { type: 'GITHUB', agentDeployment: false }],
    ['dispatched to a GitHub workflow', { type: 'HELIOS', agentDeployment: false }],
  ] as const)('should not treat a historical deployment %s that is still in progress as running', (_, historical) => {
    setEnvironment(deployment('IN_PROGRESS', historical), { effectivePlaybook: playbook });

    expect(component.isDeploymentInProgress()).toBe(false);
    expect(component.canDeploy()).toBe(true);
    expect(component.canUnlock()).toBe(true);
    expect(component.getUnlockToolTip()).toBe('Unlock Environment');
  });

  it.each([
    [false, '1'],
    [true, '2'],
  ])('should keep unlock blocked for a long-running active deployment (maintainer: %s)', (maintainer, githubId) => {
    isMaintainer = maintainer;
    currentGithubId = githubId;
    setEnvironment(deployment('IN_PROGRESS', { statusUpdatedAt: new Date(Date.now() - 21 * 60 * 1000).toISOString() }));

    expect(component.canUnlock()).toBe(false);
    expect(component.getUnlockToolTip()).toBe('Cancel the ongoing deployment before unlocking this environment.');
  });

  it('does not disable lock extension when an active deployment blocks unlock', () => {
    setEnvironment(deployment('IN_PROGRESS'));

    expect(component.canUnlock()).toBe(false);
    expect(component.canExtendLock()).toBe(true);
  });

  describe('TUM identity', () => {
    async function settle() {
      await vi.waitFor(() => expect(queryClient.isFetching()).toBe(0));
      await vi.waitFor(() => expect(fetchMock).toHaveBeenCalled());
      await vi.waitFor(() => expect(queryClient.isFetching()).toBe(0));
      fixture.detectChanges();
    }

    it('deploy button disabled with link action when required and not linked', async () => {
      tumStatus({ required: true, linked: false, idpAlias: 'tum' });
      setEnvironment(undefined);
      await settle();

      expect(component.canUserDeploy()).toBe(true);
      expect(component.tumLinkRequired()).toBe(true);
      expect(component.canDeploy()).toBe(false);
      expect(component.getDeployTooltip()).toBe('Link your TUM account to deploy to this environment.');
    });

    it('link action calls keycloak.login with idp_link:<alias from endpoint>', async () => {
      tumStatus({ required: true, linked: false, idpAlias: 'tum-production' });
      setEnvironment(undefined);
      await settle();

      const event = new MouseEvent('click');
      const stopPropagation = vi.spyOn(event, 'stopPropagation');
      component.onLinkTum(event);

      expect(stopPropagation).toHaveBeenCalled();
      expect(linkIdentityProvider).toHaveBeenCalledWith('tum-production');
    });

    it('deploy enabled when linked', async () => {
      tumStatus({ required: true, linked: true, idpAlias: 'tum' });
      setEnvironment(undefined, { effectivePlaybook: playbook });
      await settle();

      expect(component.tumLinkRequired()).toBe(false);
      expect(component.canDeploy()).toBe(true);
    });

    it('deploy enabled when the TUM identity is not required', async () => {
      tumStatus({ required: false, linked: false, idpAlias: 'tum' });
      setEnvironment(undefined, { effectivePlaybook: playbook });
      await settle();

      expect(component.tumLinkRequired()).toBe(false);
      expect(component.canDeploy()).toBe(true);
    });
  });
  describe('playbook location', () => {
    it('should disable deploy for an environment without a playbook location', () => {
      isMaintainer = true;
      setEnvironment(undefined, { repository });

      expect(component.playbookMissing()).toBe(true);
      expect(component.canDeploy()).toBe(false);
      expect(component.getDeployTooltip()).toBe('No Ansible playbook is configured for this environment.');
      expect(component.playbookGuideLink()).toBe('/repo/5/environment/runner-setup/playbook');
    });

    it('offers no link to the maintainer-only playbook guide to non-maintainers', () => {
      isMaintainer = false;
      setEnvironment(undefined, { repository });

      expect(component.playbookGuideLink()).toBeNull();
    });

    it('allows deploy once a playbook location is in effect', () => {
      setEnvironment(undefined, { effectivePlaybook: playbook });

      expect(component.playbookMissing()).toBe(false);
      expect(component.canDeploy()).toBe(true);
    });

    it('still offers cancel for a running Helios Runner deployment without a playbook location', () => {
      setEnvironment(deployment('IN_PROGRESS'));

      expect(component.canCancelDeployment()).toBe(true);
    });

    describe('rendered', () => {
      beforeEach(async () => {
        TestBed.resetTestingModule();
        await TestBed.configureTestingModule({
          imports: [EnvironmentActionsComponent],
          providers: [
            provideZonelessChangeDetection(),
            provideNoopAnimations(),
            provideRouter([]),
            provideQueryClient(queryClient),
            DatePipe,
            {
              provide: KeycloakService,
              useValue: {
                isLoggedIn: () => true,
                getUserGithubId: () => currentGithubId,
                getPreferredUsername: () => 'test-user',
                isCurrentUser: () => true,
                linkIdentityProvider,
              },
            },
            { provide: PermissionService, useValue: { hasWritePermission: () => true, isAtLeastMaintainer: () => isMaintainer } },
          ],
        }).compileComponents();
        fixture = TestBed.createComponent(EnvironmentActionsComponent);
        component = fixture.componentInstance;
      });

      const deployButton = () =>
        Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('button')).find(button => button.textContent?.includes('Deploy')) as HTMLButtonElement | undefined;
      const hint = () => (fixture.nativeElement as HTMLElement).querySelector('[data-testid="playbook-missing-hint"]') as HTMLAnchorElement | null;

      it('renders a disabled Cancelling… button for a requested cancellation', async () => {
        setEnvironment(deployment('IN_PROGRESS', { cancelRequested: true }), { locked: false });
        await fixture.whenStable();

        const button = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('button')).find(b => b.textContent?.includes('Cancelling…')) as
          HTMLButtonElement | undefined;
        expect(button).toBeTruthy();
        expect(button!.disabled).toBe(true);
      });

      it('should show an enabled Deploy and Unlock for a historical GitHub deployment still in progress', async () => {
        setEnvironment(deployment('IN_PROGRESS', { type: 'GITHUB', agentDeployment: false }), { effectivePlaybook: playbook });
        await fixture.whenStable();

        const host = fixture.nativeElement as HTMLElement;
        expect(deployButton()?.disabled).toBe(false);
        expect(Array.from(host.querySelectorAll('button')).some(button => button.textContent?.includes('Cancel'))).toBe(false);
        const unlockButton = host.querySelector('i-tabler[name="lock-open"]')?.closest('button');
        expect(unlockButton).toBeTruthy();
        expect(unlockButton?.disabled).toBe(false);
      });

      it('should not offer approving a waiting historical deployment on GitHub', async () => {
        setEnvironment(deployment('WAITING', { agentDeployment: false, workflowRunHtmlUrl: 'https://github.com/ls1intum/Helios/actions/runs/1' }), { locked: false });
        await fixture.whenStable();

        expect((fixture.nativeElement as HTMLElement).querySelector('[ptooltip="Approve deployment on GitHub"]')).toBeNull();
        expect((fixture.nativeElement as HTMLElement).innerHTML).not.toContain('Approve deployment on GitHub');
      });

      it('disables Deploy and links the hint to the playbook guide', async () => {
        isMaintainer = true;
        setEnvironment(undefined, { locked: false, repository });
        await fixture.whenStable();

        expect(deployButton()?.disabled).toBe(true);
        expect(hint()?.textContent).toContain('No Ansible playbook configured');
        expect(hint()?.getAttribute('href')).toBe('/repo/5/environment/runner-setup/playbook');
      });

      it('shows the hint without a link to non-maintainers', async () => {
        isMaintainer = false;
        setEnvironment(undefined, { locked: false, repository });
        await fixture.whenStable();

        expect(hint()?.textContent).toContain('No Ansible playbook configured');
        expect(hint()?.tagName).toBe('SPAN');
        expect(hint()?.getAttribute('href')).toBeNull();
      });

      it('shows no hint when a playbook location is in effect', async () => {
        setEnvironment(undefined, { locked: false, effectivePlaybook: playbook, repository });
        await fixture.whenStable();

        expect(hint()).toBeNull();
      });
    });
  });
});
