import { EnvironmentDeployment, EnvironmentDto } from '@app/core/modules/openapi';

type DeploymentState = NonNullable<EnvironmentDeployment['state']>;

/**
 * States in which a Helios Runner deployment can still be cancelled. A deployment awaiting approval (WAITING on the server)
 * arrives as REQUESTED.
 */
const AGENT_CANCELLABLE_STATES = new Set<DeploymentState>(['REQUESTED', 'QUEUED', 'WAITING', 'IN_PROGRESS']);

/** States in which a Helios Runner deployment is finished (or its outcome unknown) and its log no longer changes. */
const TERMINAL_STATES = new Set<DeploymentState>(['SUCCESS', 'ERROR', 'FAILURE', 'INACTIVE', 'CANCELLED', 'UNKNOWN']);

/**
 * Whether the latest deployment of the environment was run by the Helios Runner, so it has a log and can be cancelled by its
 * Helios deployment id. Every new deployment is; historical deployments of the retired GitHub method are not.
 */
export function isAgentDeployment(environment: Pick<EnvironmentDto, 'latestDeployment'>): boolean {
  return environment.latestDeployment?.agentDeployment === true;
}

export function isAgentCancellable(deployment: EnvironmentDeployment | undefined): boolean {
  return !!deployment?.state && AGENT_CANCELLABLE_STATES.has(deployment.state);
}

export function isTerminalDeploymentState(state: EnvironmentDeployment['state'] | undefined): boolean {
  return !!state && TERMINAL_STATES.has(state);
}

/** The project has a Helios Runner, but none serving this environment is reachable. */
export function isAgentOffline(environment: Pick<EnvironmentDto, 'agentOnline'>): boolean {
  return environment.agentOnline === false;
}

/** The project has no enabled Helios Runner at all (the server leaves agentOnline empty). */
export function hasNoHeliosRunner(environment: Pick<EnvironmentDto, 'agentOnline'>): boolean {
  return typeof environment.agentOnline !== 'boolean';
}
