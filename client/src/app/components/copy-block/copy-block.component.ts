import { ChangeDetectionStrategy, Component, inject, input } from '@angular/core';
import { provideTablerIcons, TablerIconComponent } from 'angular-tabler-icons';
import { IconCopy } from 'angular-tabler-icons/icons';
import { MessageService } from 'primeng/api';
import { Button } from 'primeng/button';
import { TooltipModule } from 'primeng/tooltip';

/** A command or file shown verbatim, with a button that copies it to the clipboard. */
@Component({
  selector: 'app-copy-block',
  imports: [Button, TooltipModule, TablerIconComponent],
  providers: [provideTablerIcons({ IconCopy })],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="relative group rounded-lg bg-surface-100 dark:bg-surface-800 ring-1 ring-surface-200 dark:ring-surface-700">
      <pre class="overflow-x-auto p-3 pr-12 text-xs leading-relaxed font-mono whitespace-pre"><code>{{ text() }}</code></pre>
      <p-button
        class="absolute top-1 right-1"
        severity="secondary"
        [text]="true"
        size="small"
        pTooltip="Copy"
        tooltipPosition="left"
        ariaLabel="Copy to clipboard"
        (onClick)="copy()"
        data-testid="copy-block-button"
      >
        <i-tabler name="copy" class="!size-4" />
      </p-button>
    </div>
  `,
})
export class CopyBlockComponent {
  private messageService = inject(MessageService);

  text = input.required<string>();

  copy() {
    navigator.clipboard
      .writeText(this.text())
      .then(() => this.messageService.add({ severity: 'info', summary: 'Copied', detail: 'Copied to clipboard' }))
      .catch(() => this.messageService.add({ severity: 'warn', summary: 'Copy failed', detail: 'Could not access clipboard' }));
  }
}
