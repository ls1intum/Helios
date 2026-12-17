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
    statusUpdatedAt: new Date().toISOString(),
    workflowRunHtmlUrl: 'https://github.com/ls1intum/Helios/actions/runs/1',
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

  it('keeps cancel available while an active deployment has a workflow run URL', () => {
    setEnvironment(deployment('IN_PROGRESS'));

    expect(component.canCancelDeployment()).toBe(true);
    expect(component.getCancelDeploymentToolTip()).toBe('This will cancel the ongoing deployment.');
  });

  // A Helios deployment awaiting approval (WAITING on the server) arrives as REQUESTED.
  it.each(['REQUESTED', 'QUEUED', 'IN_PROGRESS'] as const)('offers cancel for a %s Helios Runner deployment that has no workflow run URL', state => {
    setEnvironment(deployment(state, { workflowRunHtmlUrl: undefined }), { deploymentMethod: 'AGENT' });

    expect(component.canCancelDeployment()).toBe(true);
  });

  it('does not offer cancel without a workflow run URL for GitHub deployments', () => {
    setEnvironment(deployment('IN_PROGRESS', { workflowRunHtmlUrl: undefined }), { deploymentMethod: 'GITHUB' });

    expect(component.canCancelDeployment()).toBe(false);
  });

  it('does not offer cancel for a Helios Runner deployment that is not cancellable', () => {
    setEnvironment(deployment('PENDING', { workflowRunHtmlUrl: undefined }), { deploymentMethod: 'AGENT' });

    expect(component.canCancelDeployment()).toBe(false);
  });

  describe('requested cancellation', () => {
    const agentRunning = (overrides: Partial<EnvironmentDeployment> = {}) => deployment('IN_PROGRESS', { workflowRunHtmlUrl: undefined, ...overrides });

    it('disables cancel once the server reports a requested cancellation', () => {
      setEnvironment(agentRunning({ cancelRequested: true }), { deploymentMethod: 'AGENT' });

      expect(component.isCancelling()).toBe(true);
      expect(component.canCancelDeployment()).toBe(false);
      expect(component.getCancelDeploymentToolTip()).toBe('Cancellation requested; the Helios Runner stops the playbook shortly.');
    });

    it('disables cancel while the cancellation request is pending', () => {
      setEnvironment(agentRunning({ cancelRequested: false }), { deploymentMethod: 'AGENT' });
      fixture.componentRef.setInput('cancelPending', true);

      expect(component.canCancelDeployment()).toBe(false);
      expect(component.getCancelDeploymentToolTip()).toBe('Cancellation requested; the Helios Runner stops the playbook shortly.');
    });

    it('enables cancel again when the pending request failed', () => {
      setEnvironment(agentRunning(), { deploymentMethod: 'AGENT' });
      fixture.componentRef.setInput('cancelPending', true);
      expect(component.canCancelDeployment()).toBe(false);

      fixture.componentRef.setInput('cancelPending', false);

      expect(component.canCancelDeployment()).toBe(true);
      expect(component.getCancelDeploymentToolTip()).toBe('This will cancel the ongoing deployment.');
    });

    it('leaves GitHub deployments unaffected', () => {
      setEnvironment(deployment('IN_PROGRESS', { cancelRequested: true }), { deploymentMethod: 'GITHUB' });
      fixture.componentRef.setInput('cancelPending', true);

      expect(component.isCancelling()).toBe(false);
      expect(component.canCancelDeployment()).toBe(true);
    });
  });

  it('does not block unlock for active pure GitHub deployments without a status update timestamp', () => {
    const activeGitHubDeployment = deployment('IN_PROGRESS', {
      type: 'GITHUB',
    });
    delete activeGitHubDeployment.statusUpdatedAt;
    setEnvironment(activeGitHubDeployment);

    expect(component.isDeploymentInProgress()).toBe(true);
    expect(component.canUnlock()).toBe(true);
    expect(component.getUnlockToolTip()).toBe('Unlock Environment');
  });

  it('blocks unlock for active Helios-backed GitHub deployments with a status update timestamp', () => {
    setEnvironment(
      deployment('IN_PROGRESS', {
        type: 'GITHUB',
      })
    );

    expect(component.isDeploymentInProgress()).toBe(true);
    expect(component.canUnlock()).toBe(false);
    expect(component.getUnlockToolTip()).toBe('Cancel the ongoing deployment before unlocking this environment.');
  });

  it('allows the lock owner to unlock stale active deployments', () => {
    isMaintainer = false;
    currentGithubId = '1';
    setEnvironment(
      deployment('IN_PROGRESS', {
        statusUpdatedAt: new Date(Date.now() - 21 * 60 * 1000).toISOString(),
      })
    );

    expect(component.canUnlock()).toBe(true);
    expect(component.getUnlockToolTip()).toBe('Deployment appears stale. You can unlock this environment.');
  });

  it('allows maintainers to unlock stale active deployments on another user’s lock', () => {
    isMaintainer = true;
    currentGithubId = '2';
    setEnvironment(
      deployment('IN_PROGRESS', {
        statusUpdatedAt: new Date(Date.now() - 21 * 60 * 1000).toISOString(),
      })
    );

    expect(component.canUnlock()).toBe(true);
    expect(component.getUnlockToolTip()).toBe('Deployment appears stale. You can unlock this environment.');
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
      setEnvironment(undefined, { deploymentMethod: 'AGENT' });
      await settle();

      expect(component.canUserDeploy()).toBe(true);
      expect(component.tumLinkRequired()).toBe(true);
      expect(component.canDeploy()).toBe(false);
      expect(component.getDeployTooltip()).toBe('Link your TUM account to deploy to this environment.');
    });

    it('link action calls keycloak.login with idp_link:<alias from endpoint>', async () => {
      tumStatus({ required: true, linked: false, idpAlias: 'tum-production' });
      setEnvironment(undefined, { deploymentMethod: 'AGENT' });
      await settle();

      const event = new MouseEvent('click');
      const stopPropagation = vi.spyOn(event, 'stopPropagation');
      component.onLinkTum(event);

      expect(stopPropagation).toHaveBeenCalled();
      expect(linkIdentityProvider).toHaveBeenCalledWith('tum-production');
    });

    it('deploy enabled when linked', async () => {
      tumStatus({ required: true, linked: true, idpAlias: 'tum' });
      setEnvironment(undefined, { deploymentMethod: 'AGENT', effectivePlaybook: playbook });
      await settle();

      expect(component.tumLinkRequired()).toBe(false);
      expect(component.canDeploy()).toBe(true);
    });

    it('deploy enabled when the TUM identity is not required', async () => {
      tumStatus({ required: false, linked: false, idpAlias: 'tum' });
      setEnvironment(undefined, { deploymentMethod: 'AGENT', effectivePlaybook: playbook });
      await settle();

      expect(component.tumLinkRequired()).toBe(false);
      expect(component.canDeploy()).toBe(true);
    });

    it('GITHUB env unaffected', async () => {
      tumStatus({ required: true, linked: false, idpAlias: 'tum' });
      setEnvironment(undefined, { deploymentMethod: 'GITHUB' });
      await settle();

      expect(component.tumLinkRequired()).toBe(false);
      expect(component.canDeploy()).toBe(true);
      expect(component.getDeployTooltip()).toBe('This will deploy to the server.');
    });
  });
  describe('playbook location', () => {
    it('disables deploy for a Helios Runner environment without a playbook location', () => {
      isMaintainer = true;
      setEnvironment(undefined, { deploymentMethod: 'AGENT', repository });

      expect(component.playbookMissing()).toBe(true);
      expect(component.canDeploy()).toBe(false);
      expect(component.getDeployTooltip()).toBe('No Ansible playbook is configured for this Helios Runner environment.');
      expect(component.playbookGuideLink()).toBe('/repo/5/environment/runner-setup/playbook');
    });

    it('offers no link to the maintainer-only playbook guide to non-maintainers', () => {
      isMaintainer = false;
      setEnvironment(undefined, { deploymentMethod: 'AGENT', repository });

      expect(component.playbookGuideLink()).toBeNull();
    });

    it('allows deploy once a playbook location is in effect', () => {
      setEnvironment(undefined, { deploymentMethod: 'AGENT', effectivePlaybook: playbook });

      expect(component.playbookMissing()).toBe(false);
      expect(component.canDeploy()).toBe(true);
    });

    it('does not require a playbook for GitHub environments', () => {
      setEnvironment(undefined, { deploymentMethod: 'GITHUB' });

      expect(component.playbookMissing()).toBe(false);
      expect(component.canDeploy()).toBe(true);
    });

    it('still offers cancel for a running Helios Runner deployment without a playbook location', () => {
      setEnvironment(deployment('IN_PROGRESS', { workflowRunHtmlUrl: undefined }), { deploymentMethod: 'AGENT' });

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
            {
              provide: KeycloakService,
              useValue: { isLoggedIn: () => true, getUserGithubId: () => currentGithubId, getPreferredUsername: () => 'test-user', linkIdentityProvider },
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
        setEnvironment(deployment('IN_PROGRESS', { workflowRunHtmlUrl: undefined, cancelRequested: true }), { deploymentMethod: 'AGENT', locked: false });
        await fixture.whenStable();

        const button = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('button')).find(b => b.textContent?.includes('Cancelling…')) as
          HTMLButtonElement | undefined;
        expect(button).toBeTruthy();
        expect(button!.disabled).toBe(true);
      });

      it('disables Deploy and links the hint to the playbook guide', async () => {
        isMaintainer = true;
        setEnvironment(undefined, {
          locked: false,
          deploymentMethod: 'AGENT',
          repository,
        });
        await fixture.whenStable();

        expect(deployButton()?.disabled).toBe(true);
        expect(hint()?.textContent).toContain('No Ansible playbook configured');
        expect(hint()?.getAttribute('href')).toBe('/repo/5/environment/runner-setup/playbook');
      });

      it('shows the hint without a link to non-maintainers', async () => {
        isMaintainer = false;
        setEnvironment(undefined, { locked: false, deploymentMethod: 'AGENT', repository });
        await fixture.whenStable();

        expect(hint()?.textContent).toContain('No Ansible playbook configured');
        expect(hint()?.tagName).toBe('SPAN');
        expect(hint()?.getAttribute('href')).toBeNull();
      });

      it('shows no hint when a playbook location is in effect', async () => {
        setEnvironment(undefined, { locked: false, deploymentMethod: 'AGENT', effectivePlaybook: playbook, repository });
        await fixture.whenStable();

        expect(hint()).toBeNull();
      });
    });
  });
});
