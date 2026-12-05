import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core';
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
    // One final fetch happens when the state turns terminal; after that polling stops.
    refetchInterval: this.isTerminal() ? false : AGENT_LOG_POLL_INTERVAL_MS,
    refetchIntervalInBackground: false,
  }));

  readonly lines = computed(() => this.logQuery.data()?.lines ?? []);
  readonly truncated = computed(() => !!this.logQuery.data()?.truncated);
}
