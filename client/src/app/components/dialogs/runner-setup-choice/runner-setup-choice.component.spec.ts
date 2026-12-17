import { provideZonelessChangeDetection } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideNoopAnimations } from '@angular/platform-browser/animations';
import { provideRouter, Router } from '@angular/router';
import { RunnerSetupChoiceComponent } from './runner-setup-choice.component';

describe('RunnerSetupChoiceComponent', () => {
  let fixture: ComponentFixture<RunnerSetupChoiceComponent>;
  let navigate: ReturnType<typeof vi.fn>;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [RunnerSetupChoiceComponent],
      providers: [provideZonelessChangeDetection(), provideNoopAnimations(), provideRouter([])],
    }).compileComponents();
    navigate = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true) as unknown as ReturnType<typeof vi.fn>;
    fixture = TestBed.createComponent(RunnerSetupChoiceComponent);
    fixture.componentRef.setInput('isVisible', true);
    fixture.componentRef.setInput('repositoryId', 3);
    fixture.detectChanges();
    await fixture.whenStable();
  });

  const button = (testId: string) => document.querySelector(`[data-testid="${testId}"] button`) as HTMLButtonElement;

  it('offers the three setup guides in order, with who does each', () => {
    expect(document.body.textContent).toContain('Setup Helios Runner');
    const steps = Array.from(document.querySelectorAll('[data-testid^="runner-setup-step-"]'));
    expect(steps.map(step => step.getAttribute('data-testid'))).toEqual(['runner-setup-step-playbook', 'runner-setup-step-helios', 'runner-setup-step-vm']);
    expect(steps[0].textContent).toContain('1');
    expect(steps[0].textContent).toContain('Maintainer');
    expect(steps[1].textContent).toContain('2');
    expect(steps[1].textContent).toContain('Project admin');
    expect(steps[2].textContent).toContain('3');
    expect(steps[2].textContent).toContain('VM operator');
    expect(button('runner-setup-playbook')).toBeTruthy();
    expect(button('runner-setup-helios')).toBeTruthy();
    expect(button('runner-setup-vm')).toBeTruthy();
  });

  it.each([
    ['runner-setup-playbook', 'playbook'],
    ['runner-setup-helios', 'helios'],
    ['runner-setup-vm', 'vm'],
  ])('%s navigates to the guide and closes the dialog', async (testId, guide) => {
    button(testId).click();
    await fixture.whenStable();
    expect(navigate).toHaveBeenCalledWith(['/repo', 3, 'environment', 'runner-setup', guide]);
    expect(fixture.componentInstance.isVisible()).toBe(false);
  });
});
