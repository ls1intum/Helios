import { provideZonelessChangeDetection } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { MessageService } from 'primeng/api';
import { provideQueryClient, QueryClient } from '@tanstack/angular-query-experimental';
import { vi } from 'vitest';
import { client } from '@app/core/modules/openapi/client.gen';
import { getTumIdentityStatusQueryKey, myPendingApprovalsQueryKey } from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { KeycloakService } from '@app/core/services/keycloak/keycloak.service';
import { HANDLED_LOCALLY_HEADER } from '@app/core/utils/error-handling';
import { PendingApprovalsComponent } from './pending-approvals.component';

/** Answers the next API call with the given status and JSON body, like the Helios server would. */
function respondWith(fetchMock: ReturnType<typeof vi.fn>, status: number, body: object) {
  fetchMock.mockResolvedValue(new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } }));
}

describe('PendingApprovalsComponent', () => {
  let fixture: ComponentFixture<PendingApprovalsComponent>;
  let queryClient: QueryClient;
  let fetchMock: ReturnType<typeof vi.fn>;
  let add: ReturnType<typeof vi.spyOn>;
  let linkIdentityProvider: ReturnType<typeof vi.fn>;

  const row = {
    approvalRequestId: 31,
    deploymentId: 9524,
    environmentName: 'test-server-7',
    repositoryNameWithOwner: 'ls1intum/Helios',
    requestedAt: '2026-07-21T10:00:00Z',
  };

  beforeEach(async () => {
    fetchMock = vi.fn();
    client.setConfig({ baseUrl: 'http://localhost', fetch: fetchMock as unknown as typeof fetch });
    queryClient = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false }, mutations: { retry: false } } });
    queryClient.setQueryData(myPendingApprovalsQueryKey(), [row]);
    queryClient.setQueryData(getTumIdentityStatusQueryKey(), { required: true, linked: true, idpAlias: 'tum' });
    linkIdentityProvider = vi.fn();

    await TestBed.configureTestingModule({
      imports: [PendingApprovalsComponent],
      providers: [
        provideZonelessChangeDetection(),
        provideRouter([]),
        provideQueryClient(queryClient),
        { provide: KeycloakService, useValue: { isLoggedIn: () => true, linkIdentityProvider } },
      ],
    }).compileComponents();

    fixture = TestBed.createComponent(PendingApprovalsComponent);
    add = vi.spyOn(fixture.debugElement.injector.get(MessageService), 'add');
    fixture.detectChanges();
  });

  afterEach(() => {
    queryClient.clear();
    client.setConfig({ fetch: undefined as unknown as typeof fetch });
  });

  function linkTumButton(): HTMLButtonElement | null {
    const buttons = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('button'));
    return buttons.find(b => b.textContent?.includes('Link TUM account')) ?? null;
  }

  it('offers TUM linking to a reviewer without a linked TUM account', async () => {
    queryClient.setQueryData(getTumIdentityStatusQueryKey(), { required: true, linked: false, idpAlias: 'tum-production' });
    await vi.waitFor(() => expect(fixture.componentInstance.tumLinkRequired()).toBe(true));
    fixture.detectChanges();

    const button = linkTumButton();
    expect(button).not.toBeNull();
    button?.click();
    expect(linkIdentityProvider).toHaveBeenCalledWith('tum-production');
  });

  it('does not offer TUM linking when the account is already linked', async () => {
    fixture.detectChanges();
    await fixture.whenStable();

    expect(linkTumButton()).toBeNull();
  });

  it('should list the deployment without a GitHub workflow run column', async () => {
    await fixture.whenStable();
    const host = fixture.nativeElement as HTMLElement;
    const headers = Array.from(host.querySelectorAll('th')).map(th => th.textContent?.trim());
    expect(headers).toEqual(['Environment', 'Repository', 'Triggered by', 'Branch / SHA', 'Waiting since', 'Actions']);
    expect(host.textContent).toContain('test-server-7');
    expect(host.textContent).not.toContain('Run #');
  });

  it('shows one informational notice with the server message when the request is no longer actionable', async () => {
    const message = 'This deployment is no longer waiting for approval.';
    respondWith(fetchMock, 409, { status: 409, message });

    await fixture.componentInstance.approveMutation.mutateAsync(9524).catch(() => undefined);

    expect(add).toHaveBeenCalledTimes(1);
    expect(add).toHaveBeenCalledWith(expect.objectContaining({ severity: 'info', summary: 'No longer waiting for approval', detail: message }));
  });

  it('shows one error with the server message for any other failure', async () => {
    const message = 'Helios could not record your decision.';
    respondWith(fetchMock, 500, { status: 500, message });

    await fixture.componentInstance.declineMutation.mutateAsync(9524).catch(() => undefined);

    expect(add).toHaveBeenCalledTimes(1);
    expect(add).toHaveBeenCalledWith(expect.objectContaining({ severity: 'error', summary: 'Decline failed', detail: message }));
  });

  it('falls back to a plain-language message when the server sends no details', async () => {
    respondWith(fetchMock, 500, {});

    await fixture.componentInstance.approveMutation.mutateAsync(9524).catch(() => undefined);

    expect(add).toHaveBeenCalledTimes(1);
    const toast = add.mock.calls[0][0] as { severity: string; summary: string; detail: string };
    expect(toast.severity).toBe('error');
    expect(toast.summary).toBe('Approve failed');
    expect(toast.detail).not.toContain('server logs');
  });

  it('suppresses the global error toast for its own calls and refreshes the list afterwards', async () => {
    respondWith(fetchMock, 409, { status: 409, message: 'gone' });
    const invalidate = vi.spyOn(queryClient, 'invalidateQueries');

    await fixture.componentInstance.approveMutation.mutateAsync(9524).catch(() => undefined);

    const sent = fetchMock.mock.calls[0][0] as Request;
    expect(sent.url).toContain('/api/deployments/9524/approve');
    expect(sent.headers.get(HANDLED_LOCALLY_HEADER)).toBe('true');
    expect(invalidate).toHaveBeenCalledWith({ queryKey: myPendingApprovalsQueryKey() });
  });
});
