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

  it('should point VM operators to the setup scripts', () => {
    const hint: HTMLElement = fixture.nativeElement.querySelector('[data-testid="setup-scripts"]');
    expect(hint.textContent).toContain('helios-runner-add-project');
    expect(hint.querySelector('a')?.getAttribute('href')).toBe('https://github.com/ls1intum/Helios/blob/staging/docs/admin/helios-runner-scripts.rst');
  });

  it('should explain that environment names must match Helios exactly', () => {
    const fields: HTMLElement = fixture.nativeElement.querySelector('[data-testid="config-fields"]');
    expect(fields.textContent).toContain('exactly as Helios shows it');
  });

  it('should explain how to add an environment later with a restart, then tell the project admin', () => {
    const section: HTMLElement = fixture.nativeElement.querySelector('[data-testid="add-environment"]');
    expect(section.textContent).toContain('sudo systemctl restart helios-agent@<project>');
    expect(section.textContent).toContain('tell the project admin');
  });

  it('should contain no Helios admin calls', () => {
    expect(fixture.nativeElement.textContent).not.toContain('/api/agents');
    expect(fixture.nativeElement.textContent).not.toContain('X-Repository-Id');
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

  it('should list what the VM operator receives and link to the Helios guide', () => {
    const intro: HTMLElement = fixture.nativeElement.querySelector('[data-testid="intro"]');
    expect(intro.textContent).toContain('VM operator');
    expect(intro.querySelector('[data-testid="handover"]')?.textContent).toContain('enrollment token');
    expect(intro.querySelector('a')?.getAttribute('href')).toBe('/repo/7/environment/runner-setup/helios');
  });

  it('should start with the enrollment token from the project admin and then tell the project admin', () => {
    const project: HTMLElement = fixture.nativeElement.querySelector('[data-testid="once-per-project"]');
    const steps: HTMLElement[] = Array.from(project.querySelectorAll(':scope > li'));
    const firstStart = steps.find(step => step.textContent?.includes('Start the Helios Runner for the first time'));
    expect(firstStart?.textContent).toContain('enrollment token from the project admin');
    // The token goes into a root-only file; Environment= in a drop-in is readable by every local user.
    expect(firstStart?.textContent).toContain('sudo install -m 600 -o root -g root /dev/null /etc/helios-agent/<project>/enrollment.env');
    expect(firstStart?.textContent).toContain('HELIOS_ENROLLMENT_TOKEN=<enrollment-token>');
    expect(firstStart?.textContent).toContain('EnvironmentFile=/etc/helios-agent/<project>/enrollment.env');
    expect(firstStart?.textContent).not.toContain('Environment=HELIOS_ENROLLMENT_TOKEN');
    expect(firstStart?.textContent).toContain(
      'sudo rm -r /etc/systemd/system/helios-agent@<project>.service.d /etc/helios-agent/<project>/enrollment.env && sudo systemctl daemon-reload'
    );
    expect(steps[steps.length - 1].textContent).toContain('14. Tell the project admin');
  });

  it('should explain how to enroll a replaced Helios Runner again', () => {
    const reEnroll: HTMLElement = fixture.nativeElement.querySelector('[data-testid="re-enroll"]');
    expect(reEnroll.textContent).toContain('new enrollment token');
    expect(reEnroll.textContent).toContain('write the new token into the file');
    expect(fixture.nativeElement.textContent).toContain('sudo rm /var/lib/helios-agent-<project>/token');
  });
});
