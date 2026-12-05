import { ChangeDetectionStrategy, Component, computed, effect, input, untracked } from '@angular/core';
import { EnvironmentDeployment } from '@app/core/modules/openapi';
import { getAgentDeploymentLogOptions } from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { injectQuery } from '@tanstack/angular-query-experimental';
import { isTerminalDeploymentState } from '../agent-deployment';

export const AGENT_LOG_POLL_INTERVAL_MS = 3000;

/** Live output of a Helios Runner deployment. Polls while the deployment is running. */
@Component({
  selector: 'app-agent-log',
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './agent-log.component.html',
})
export class AgentLogComponent {
  readonly heliosDeploymentId = input.required<number>();
  readonly state = input<EnvironmentDeployment['state']>();

  readonly isTerminal = computed(() => isTerminalDeploymentState(this.state()));

  readonly logQuery = injectQuery(() => ({
    ...getAgentDeploymentLogOptions({ path: { id: this.heliosDeploymentId() } }),
    // Always re-read on mount: the global stale time would otherwise serve a cached log.
    staleTime: 0,
    // Polling stops once the state is terminal; the final fetch is triggered in the constructor.
    refetchInterval: this.isTerminal() ? false : AGENT_LOG_POLL_INTERVAL_MS,
    refetchIntervalInBackground: false,
  }));

  private wasTerminal = this.isTerminal();

  constructor() {
    // Lines written between the last poll and the terminal transition (often the failure output) need one last read.
    effect(() => {
      const terminal = this.isTerminal();
      untracked(() => {
        if (terminal && !this.wasTerminal) {
          void this.logQuery.refetch();
        }
        this.wasTerminal = terminal;
      });
    });
  }

  readonly lines = computed(() => this.logQuery.data()?.lines ?? []);
  readonly truncated = computed(() => !!this.logQuery.data()?.truncated);
}
