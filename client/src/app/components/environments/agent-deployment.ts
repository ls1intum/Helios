import { EnvironmentDeployment, EnvironmentDto } from '@app/core/modules/openapi';

type DeploymentState = NonNullable<EnvironmentDeployment['state']>;

/**
 * States in which a Helios Runner deployment can still be cancelled. A deployment awaiting approval (WAITING on the server)
 * arrives as REQUESTED.
 */
const AGENT_CANCELLABLE_STATES = new Set<DeploymentState>(['REQUESTED', 'QUEUED', 'WAITING', 'IN_PROGRESS']);

/** States in which a Helios Runner deployment is finished (or its outcome unknown) and its log no longer changes. */
const TERMINAL_STATES = new Set<DeploymentState>(['SUCCESS', 'ERROR', 'FAILURE', 'INACTIVE', 'CANCELLED', 'UNKNOWN']);

/** Whether the latest deployment of the environment is run by the Helios Runner (a Helios-native deployment record). */
export function isAgentDeployment(environment: Pick<EnvironmentDto, 'deploymentMethod' | 'latestDeployment'>): boolean {
  return environment.deploymentMethod === 'AGENT' && environment.latestDeployment?.type === 'HELIOS';
}

export function isAgentCancellable(deployment: EnvironmentDeployment | undefined): boolean {
  return !!deployment?.state && AGENT_CANCELLABLE_STATES.has(deployment.state);
}

export function isTerminalDeploymentState(state: EnvironmentDeployment['state'] | undefined): boolean {
  return !!state && TERMINAL_STATES.has(state);
}

/** The Helios Runner is known to be unreachable for this environment. */
export function isAgentOffline(environment: Pick<EnvironmentDto, 'deploymentMethod' | 'agentOnline'>): boolean {
  return environment.deploymentMethod === 'AGENT' && environment.agentOnline === false;
}
