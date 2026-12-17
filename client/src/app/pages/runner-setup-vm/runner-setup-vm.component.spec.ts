import { provideZonelessChangeDetection } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { provideQueryClient, QueryClient } from '@tanstack/angular-query-experimental';
import { MessageService } from 'primeng/api';
import { RunnerSetupVmComponent } from './runner-setup-vm.component';

describe('RunnerSetupVmComponent', () => {
  let fixture: ComponentFixture<RunnerSetupVmComponent>;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [RunnerSetupVmComponent],
      providers: [provideZonelessChangeDetection(), provideRouter([]), provideQueryClient(new QueryClient()), MessageService],
    }).compileComponents();
    fixture = TestBed.createComponent(RunnerSetupVmComponent);
    fixture.componentRef.setInput('repositoryId', 7);
    fixture.detectChanges();
  });

  it('should tie a Helios Runner to the environments of one repository in Helios', () => {
    const section: HTMLElement = fixture.nativeElement.querySelector('[data-testid="runner-per-project"]');
    expect(section.textContent).toContain('A project is one repository in Helios');
    expect(section.textContent).toContain('cannot be assigned environments of another repository');
  });

  it('should explain that environment names must match Helios exactly', () => {
    const fields: HTMLElement = fixture.nativeElement.querySelector('[data-testid="config-fields"]');
    expect(fields.textContent).toContain('exactly as Helios shows it');
  });

  it('should explain how to add an environment later with a restart and an assignment', () => {
    const section: HTMLElement = fixture.nativeElement.querySelector('[data-testid="add-environment"]');
    expect(section.textContent).toContain('sudo systemctl restart helios-agent@<project>');
    expect(section.textContent).toContain('/api/agents/<agent-id>/environments');
    expect(section.textContent).toContain('X-Repository-Id: 7');
  });

  it('should install a systemd template that runs each project as its own user', () => {
    const section: HTMLElement = fixture.nativeElement.querySelector('[data-testid="systemd-unit"]');
    expect(section.textContent).toContain('sudoedit /etc/systemd/system/helios-agent@.service');
    expect(section.textContent).toContain('User=helios-agent-%i');
    expect(section.textContent).toContain('-config /etc/helios-agent/%i/config.yaml');
    expect(section.textContent).toContain('StateDirectory=helios-agent-%i');
  });

  it('should set up each project with its own user, configuration and service instance', () => {
    const project: HTMLElement = fixture.nativeElement.querySelector('[data-testid="once-per-project"]');
    expect(project.textContent).toContain('useradd --system --home-dir /var/lib/helios-agent-<project>');
    expect(project.textContent).toContain('sudo -u helios-agent-<project> env HOME=/var/lib/helios-agent-<project>');
    expect(project.textContent).toContain('token_file: /var/lib/helios-agent-<project>/token');
    expect(project.textContent).toContain('sudo systemctl edit helios-agent@<project>');
    expect(project.textContent).toContain('sudo systemctl enable --now helios-agent@<project>');
    expect(project.textContent).toContain('sudo rm -r /etc/systemd/system/helios-agent@<project>.service.d');
  });

  it('should say who does each step and where', () => {
    const roles: HTMLElement = fixture.nativeElement.querySelector('[data-testid="roles"]');
    expect(roles.textContent).toContain('VM operator');
    expect(roles.textContent).toContain('Project admin');
    const stepRoles: HTMLElement[] = Array.from(fixture.nativeElement.querySelectorAll('[data-testid="step-roles"]'));
    expect(stepRoles).toHaveLength(16);
    expect(stepRoles[11].textContent).toContain('In Helios: project admin');
    expect(stepRoles[0].textContent).toContain('On the VM: VM operator');
  });
});
