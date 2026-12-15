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

  it('offers the two setup guides', () => {
    expect(document.body.textContent).toContain('Setup Helios Runner');
    expect(button('runner-setup-vm')).toBeTruthy();
    expect(button('runner-setup-playbook')).toBeTruthy();
  });

  it.each([
    ['runner-setup-vm', 'vm'],
    ['runner-setup-playbook', 'playbook'],
  ])('%s navigates to the guide and closes the dialog', async (testId, guide) => {
    button(testId).click();
    await fixture.whenStable();
    expect(navigate).toHaveBeenCalledWith(['/repo', 3, 'environment', 'runner-setup', guide]);
    expect(fixture.componentInstance.isVisible()).toBe(false);
  });
});
