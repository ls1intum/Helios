import { ChangeDetectionStrategy, Component, inject, input, model } from '@angular/core';
import { Router } from '@angular/router';
import { provideTablerIcons, TablerIconComponent } from 'angular-tabler-icons';
import { IconFileCode, IconServer2, IconServerBolt } from 'angular-tabler-icons/icons';
import { Button } from 'primeng/button';
import { Dialog } from 'primeng/dialog';

/** The two Helios Runner setup guides: the VM that runs the agent, and the playbook it runs. */
export type RunnerSetupGuide = 'vm' | 'playbook';

@Component({
  selector: 'app-runner-setup-choice',
  imports: [Button, Dialog, TablerIconComponent],
  providers: [provideTablerIcons({ IconFileCode, IconServer2, IconServerBolt })],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './runner-setup-choice.component.html',
})
export class RunnerSetupChoiceComponent {
  private router = inject(Router);

  /** Two-way bind this from the parent */
  isVisible = model.required<boolean>();
  repositoryId = input.required<number>();

  open(guide: RunnerSetupGuide) {
    this.isVisible.set(false);
    this.router.navigate(['/repo', this.repositoryId(), 'environment', 'runner-setup', guide]);
  }
}
