import { provideZonelessChangeDetection } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { GitRepoSettingsDto } from '@app/core/modules/openapi';
import { getGitRepoSettingsQueryKey } from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { provideQueryClient, QueryClient } from '@tanstack/angular-query-experimental';
import { MessageService } from 'primeng/api';
import { RunnerSetupHeliosComponent } from './runner-setup-helios.component';

describe('RunnerSetupHeliosComponent', () => {
  let fixture: ComponentFixture<RunnerSetupHeliosComponent>;
  const settings: GitRepoSettingsDto = {
    lockExpirationThreshold: 60,
    playbookRepository: 'example-org/deployment',
    playbookBranch: 'main',
    playbookPath: 'playbooks/deploy.yml',
  };

  beforeEach(async () => {
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } });
    queryClient.setQueryData(getGitRepoSettingsQueryKey({ path: { repositoryId: 7 } }), settings);
    await TestBed.configureTestingModule({
      imports: [RunnerSetupHeliosComponent],
      providers: [provideZonelessChangeDetection(), provideRouter([]), provideQueryClient(queryClient), MessageService],
    }).compileComponents();
    fixture = TestBed.createComponent(RunnerSetupHeliosComponent);
    fixture.componentRef.setInput('repositoryId', 7);
    fixture.detectChanges();
    await fixture.whenStable();
  });

  const section = (testId: string): HTMLElement => fixture.nativeElement.querySelector(`[data-testid="${testId}"]`);

  it('should show the project default playbook location', () => {
    expect(section('playbook-check').textContent).toContain('example-org/deployment@main:playbooks/deploy.yml');
  });

  it('should create the Helios Runner with the repository header', () => {
    const create = section('create-runner');
    expect(create.textContent).toContain('curl -sS -X POST <helios-url>/api/agents');
    expect(create.textContent).toContain('X-Repository-Id: 7');
    expect(create.textContent).toContain('<project>-runner');
    expect(create.textContent).toContain('enr-');
  });

  it('should list what to send the VM operator', () => {
    const handover = section('handover');
    expect(handover.textContent).toContain('enrollment token');
    expect(handover.textContent).toContain('inventory group');
    expect(handover.querySelector('a')?.getAttribute('href')).toBe('/repo/7/environment/runner-setup/vm');
  });

  it('should check that the Helios Runner is online before deploying', () => {
    expect(section('online-check').textContent).toContain('"online": true');
    expect(section('switch').textContent).toContain('Deploy only after its Helios Runner is online');
  });

  it('should explain how to add an environment later', () => {
    const add = section('add-environment');
    expect(add.textContent).toContain('/api/agents/<agent-id>/environments');
    expect(add.textContent).toContain('X-Repository-Id: 7');
    expect(add.textContent).toContain('inventory group');
  });

  it('should give a replacement a new name and have it enrolled again on the VM', () => {
    const replace = section('replace-runner');
    expect(replace.textContent).toContain('<project>-runner-2');
    expect(replace.textContent).toContain('/var/lib/helios-agent-<project>/token');
  });
});
