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

  it('should explain that environment names must match Helios exactly', () => {
    const fields: HTMLElement = fixture.nativeElement.querySelector('[data-testid="config-fields"]');
    expect(fields.textContent).toContain('exactly as Helios shows it');
  });

  it('should explain how to add an environment later with a restart and an assignment', () => {
    const section: HTMLElement = fixture.nativeElement.querySelector('[data-testid="add-environment"]');
    expect(section.textContent).toContain('sudo systemctl restart helios-agent');
    expect(section.textContent).toContain('/api/agents/<agent-id>/environments');
    expect(section.textContent).toContain('X-Repository-Id: 7');
  });
});
