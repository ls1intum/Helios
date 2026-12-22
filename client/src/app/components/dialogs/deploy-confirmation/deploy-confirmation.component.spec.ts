import { ComponentFixture, TestBed } from '@angular/core/testing';
import { importProvidersFrom, signal } from '@angular/core';
import { By } from '@angular/platform-browser';
import { DeployConfirmationComponent } from './deploy-confirmation.component';
import { TestModule } from '@app/test.module';
import { EnvironmentDto, EnvironmentReviewersDto } from '@app/core/modules/openapi';
import { PermissionService } from '@app/core/services/permission.service';

describe('DeployConfirmationComponent', () => {
  let component: DeployConfirmationComponent;
  let fixture: ComponentFixture<DeployConfirmationComponent>;
  let maintainer: boolean;

  const environment: EnvironmentDto = {
    id: 1,
    name: 'production',
    displayName: 'Production',
    type: 'PRODUCTION',
    repository: {
      id: 1,
      name: 'Helios',
      nameWithOwner: 'ls1intum/Helios',
      htmlUrl: 'https://github.com/ls1intum/Helios',
      updatedAt: '2026-03-09T10:00:00Z',
    },
    effectivePlaybook: { repository: 'ls1intum/artemis-ansible', branch: 'main', path: 'deploy.yml' },
  };
  const withoutPlaybook = (type: EnvironmentDto['type']): EnvironmentDto => Object.assign({}, environment, { type, effectivePlaybook: undefined });

  beforeEach(async () => {
    maintainer = true;
    await TestBed.configureTestingModule({
      imports: [DeployConfirmationComponent],
      providers: [importProvidersFrom(TestModule), { provide: PermissionService, useValue: { isAtLeastMaintainer: () => maintainer } }],
    }).compileComponents();

    fixture = TestBed.createComponent(DeployConfirmationComponent);
    component = fixture.componentInstance;

    fixture.componentRef.setInput('isVisible', true);
    fixture.componentRef.setInput('environment', environment);
    component.query = {
      ...component.query,
      data: signal<EnvironmentReviewersDto>({ reviewers: [] }),
      isPending: signal(false),
    } as unknown as typeof component.query;
  });

  function getAlertMessage(): string {
    const alert = fixture.nativeElement.querySelector('[role="alert"]');
    expect(alert).toBeTruthy();
    return alert.textContent;
  }

  it('shows the source ref as branch when type is branch', async () => {
    fixture.componentRef.setInput('sourceRef', { ref: 'main', type: 'branch' });
    fixture.detectChanges();
    await fixture.whenStable();

    const deployMessage = getAlertMessage();

    expect(deployMessage).toContain('You are about to deploy to production');
    expect(deployMessage).toContain('from branch');
    expect(deployMessage).toContain('main');
  });

  it('shows the source ref as tag when type is tag', async () => {
    fixture.componentRef.setInput('sourceRef', { ref: 'v3.0.0', type: 'tag' });
    fixture.detectChanges();
    await fixture.whenStable();

    const deployMessage = getAlertMessage();

    expect(deployMessage).toContain('from tag');
    expect(deployMessage).toContain('v3.0.0');
  });

  it('omits the source ref block when no source ref is provided', async () => {
    fixture.detectChanges();
    await fixture.whenStable();

    const deployMessage = getAlertMessage();

    expect(deployMessage).toContain('You are about to deploy to production');
    expect(deployMessage).not.toContain('from branch');
    expect(deployMessage).not.toContain('from tag');
  });

  it('keeps the deploy button disabled until repository confirmation matches', async () => {
    fixture.detectChanges();
    await fixture.whenStable();

    const buttons = fixture.debugElement.queryAll(By.css('button'));
    const deployButton = buttons.find(button => button.nativeElement.textContent.includes('Deploy'))?.nativeElement as HTMLButtonElement;

    expect(deployButton.disabled).toBe(true);

    component.repoConfirm.set('ls1intum/Helios');
    fixture.detectChanges();

    expect(deployButton.disabled).toBe(false);
  });

  describe('Helios Runner', () => {
    it('should explain that the Helios Runner deploys', async () => {
      fixture.detectChanges();
      await fixture.whenStable();

      const note = fixture.nativeElement.querySelector('[data-testid="agent-deployment-note"]');
      expect(note).toBeTruthy();
      expect(note.textContent).toContain('Helios Runner');
      expect(note.textContent).not.toContain('GitHub');
    });

    it('should describe approval inside Helios when reviewers are required', async () => {
      component.query = {
        ...component.query,
        data: signal<EnvironmentReviewersDto>({ reviewers: [{ id: 1, login: 'alice', name: 'Alice', type: 'User' }] } as EnvironmentReviewersDto),
        isPending: signal(false),
      } as unknown as typeof component.query;
      fixture.detectChanges();
      await fixture.whenStable();

      const text = fixture.nativeElement.textContent;
      expect(text).toContain('approve this deployment in Helios');
      expect(text).not.toContain('pipeline pauses');
      expect(text).not.toContain('attempt to auto-approve');
    });

    it('should not show a pre-deployment workflow warning', async () => {
      fixture.componentRef.setInput('sourceRef', { ref: 'main', type: 'branch' });
      fixture.detectChanges();
      await fixture.whenStable();

      expect(fixture.nativeElement.querySelector('[data-testid="deployment-readiness-warning"]')).toBeNull();
      expect(fixture.nativeElement.textContent).not.toContain('pre-deployment workflows');
    });

    it('should disable Deploy and link to the playbook guide when no playbook location is in effect', async () => {
      fixture.componentRef.setInput('environment', withoutPlaybook('TEST'));
      fixture.detectChanges();
      await fixture.whenStable();

      const hint = fixture.nativeElement.querySelector('[data-testid="playbook-missing-hint"]');
      expect(hint?.textContent).toContain('No Ansible playbook configured');
      expect(hint?.querySelector('a')?.getAttribute('href')).toBe('/repo/1/environment/runner-setup/playbook');
      expect(component.deployDisabled()).toBe(true);
    });

    it('asks non-maintainers to contact a maintainer instead of linking the maintainer-only guide', async () => {
      maintainer = false;
      fixture.componentRef.setInput('environment', withoutPlaybook('TEST'));
      fixture.detectChanges();
      await fixture.whenStable();

      const hint = fixture.nativeElement.querySelector('[data-testid="playbook-missing-hint"]');
      expect(hint?.querySelector('a')).toBeNull();
      expect(hint?.textContent).toContain('Ask a maintainer to set the playbook in Setup Helios Runner.');
      expect(component.deployDisabled()).toBe(true);
    });

    it('should allow deploying an environment with a playbook location', async () => {
      fixture.componentRef.setInput('environment', Object.assign({}, environment, { type: 'TEST' }));
      fixture.detectChanges();
      await fixture.whenStable();

      expect(fixture.nativeElement.querySelector('[data-testid="playbook-missing-hint"]')).toBeNull();
      expect(component.deployDisabled()).toBe(false);
    });
  });
});
