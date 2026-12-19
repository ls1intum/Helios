import { ChangeDetectionStrategy, Component, inject, input, model } from '@angular/core';
import { Router } from '@angular/router';
import { provideTablerIcons, TablerIconComponent } from 'angular-tabler-icons';
import { IconFileCode, IconServer2, IconServerBolt, IconSettings } from 'angular-tabler-icons/icons';
import { Button } from 'primeng/button';
import { Dialog } from 'primeng/dialog';

/** The three Helios Runner setup guides, one per role: the playbook, the Helios part and the VM. */
export type RunnerSetupGuide = 'playbook' | 'helios' | 'vm';

interface RunnerSetupStep {
  number: number;
  guide: RunnerSetupGuide;
  icon: string;
  title: string;
  who: string;
  description: string;
  button: string;
}

/** The setup order: the playbook first, then Helios, then the VM, then back to Helios to switch the environments. */
const STEPS: readonly RunnerSetupStep[] = [
  {
    number: 1,
    guide: 'playbook',
    icon: 'file-code',
    title: 'Write the playbook',
    who: 'Maintainer',
    description: 'Write the Ansible playbook that deploys your project and tell Helios where it is.',
    button: 'Open the playbook guide',
  },
  {
    number: 2,
    guide: 'helios',
    icon: 'settings',
    title: 'Create the Helios Runner in Helios',
    who: 'Project admin',
    description: 'Create the Helios Runner, send its enrollment token to the VM operator, and switch the environments once it is online.',
    button: 'Open the Helios guide',
  },
  {
    number: 3,
    guide: 'vm',
    icon: 'server-2',
    title: 'Set up the VM',
    who: 'VM operator, for example your local ITG',
    description: 'Install the Helios Runner on a VM, give it SSH access to your servers and start it with the enrollment token. Then back to ②.',
    button: 'Open the VM guide',
  },
];

@Component({
  selector: 'app-runner-setup-choice',
  imports: [Button, Dialog, TablerIconComponent],
  providers: [provideTablerIcons({ IconFileCode, IconServer2, IconServerBolt, IconSettings })],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './runner-setup-choice.component.html',
})
export class RunnerSetupChoiceComponent {
  private router = inject(Router);

  /** Two-way bind this from the parent */
  isVisible = model.required<boolean>();
  repositoryId = input.required<number>();

  readonly steps = STEPS;

  open(guide: RunnerSetupGuide) {
    this.isVisible.set(false);
    this.router.navigate(['/repo', this.repositoryId(), 'environment', 'runner-setup', guide]);
  }
}
