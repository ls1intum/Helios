import { provideZonelessChangeDetection } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { client } from '@app/core/modules/openapi/client.gen';
import { provideQueryClient, QueryClient } from '@tanstack/angular-query-experimental';
import { getAgentDeploymentLogQueryKey } from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { vi } from 'vitest';
import { AgentLogComponent } from './agent-log.component';

describe('AgentLogComponent', () => {
  let fixture: ComponentFixture<AgentLogComponent>;
  let queryClient: QueryClient;
  let fetchMock: ReturnType<typeof vi.fn>;
  const originalConfig = client.getConfig();

  const respond = (body: { lines: string[]; truncated: boolean }) =>
    fetchMock.mockImplementation(async () => new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } }));
  const logRequests = () => fetchMock.mock.calls.filter(call => (call[0] as Request).url.endsWith('/api/deployments/helios/9/log'));
  const host = () => fixture.nativeElement as HTMLElement;

  beforeEach(async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval'] });
    fetchMock = vi.fn();
    respond({ lines: ['pulling image', 'starting containers'], truncated: false });
    client.setConfig({ baseUrl: 'http://localhost', fetch: fetchMock as unknown as typeof fetch });
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    await TestBed.configureTestingModule({
      imports: [AgentLogComponent],
      providers: [provideZonelessChangeDetection(), provideQueryClient(queryClient)],
    }).compileComponents();
    fixture = TestBed.createComponent(AgentLogComponent);
    fixture.componentRef.setInput('heliosDeploymentId', 9);
    fixture.componentRef.setInput('state', 'IN_PROGRESS');
  });

  afterEach(() => {
    vi.useRealTimers();
    queryClient.clear();
    client.setConfig({ baseUrl: originalConfig.baseUrl, fetch: originalConfig.fetch });
  });

  async function settle() {
    fixture.detectChanges();
    await vi.advanceTimersByTimeAsync(0);
    fixture.detectChanges();
  }

  it('renders the log lines', async () => {
    await settle();
    expect(host().textContent).toContain('pulling image');
    expect(host().textContent).toContain('starting containers');
  });

  it('polls every 3 seconds while the deployment is running', async () => {
    await settle();
    expect(logRequests().length).toBe(1);
    await vi.advanceTimersByTimeAsync(3000);
    expect(logRequests().length).toBe(2);
    await vi.advanceTimersByTimeAsync(3000);
    expect(logRequests().length).toBe(3);
  });

  it('fetches the log once more when the deployment turns terminal', async () => {
    await settle();
    expect(logRequests().length).toBe(1);
    respond({ lines: ['pulling image', 'deploy failed: exit 1'], truncated: false });
    fixture.componentRef.setInput('state', 'FAILURE');
    await settle();
    await vi.advanceTimersByTimeAsync(0);
    fixture.detectChanges();
    expect(logRequests().length).toBe(2);
    expect(host().textContent).toContain('deploy failed: exit 1');
  });

  it('does not serve a cached log when shown again', async () => {
    queryClient.setQueryData(getAgentDeploymentLogQueryKey({ path: { id: 9 } }), { lines: ['stale'], truncated: false });
    await settle();
    expect(logRequests().length).toBe(1);
    expect(host().textContent).toContain('pulling image');
  });

  it('stops polling once the deployment reaches a terminal status', async () => {
    await settle();
    fixture.componentRef.setInput('state', 'SUCCESS');
    await settle();
    await vi.advanceTimersByTimeAsync(3000);
    const afterTerminal = logRequests().length;
    await vi.advanceTimersByTimeAsync(9000);
    expect(logRequests().length).toBe(afterTerminal);
  });

  it('stops polling once the deployment status is unknown', async () => {
    await settle();
    fixture.componentRef.setInput('state', 'UNKNOWN');
    await settle();
    await vi.advanceTimersByTimeAsync(3000);
    const afterUnknown = logRequests().length;
    await vi.advanceTimersByTimeAsync(9000);
    expect(logRequests().length).toBe(afterUnknown);
  });

  it('stops polling when destroyed', async () => {
    await settle();
    fixture.destroy();
    const count = logRequests().length;
    await vi.advanceTimersByTimeAsync(9000);
    expect(logRequests().length).toBe(count);
  });

  it('tells the reader when the log was truncated', async () => {
    respond({ lines: ['tail line'], truncated: true });
    await settle();
    expect(host().textContent).toContain('truncated');
  });

  it('shows a placeholder while there is no output yet', async () => {
    respond({ lines: [], truncated: false });
    await settle();
    expect(host().textContent).toContain('No log output yet');
  });
});
