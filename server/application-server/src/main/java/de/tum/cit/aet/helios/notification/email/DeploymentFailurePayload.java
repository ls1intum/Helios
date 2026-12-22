package de.tum.cit.aet.helios.notification.email;

import de.tum.cit.aet.helios.notification.NotificationPreference;

/**
 * Payload for the {@code deployment-failure} e‑mail notification.
 * This payload is used to inform users about a failed deployment.
 *
 * <p>Sent to the creator of a Helios Runner deployment when it fails: the agent reports
 * {@code FAILED}, the agent abandons the job or the agent goes silent.
 *
 * @param username The username of the user who triggered the deployment.
 * @param sourceBranch The source branch of the deployment.
 * @param pullRequest The pull request associated with the deployment.
 * @param environment The environment where the deployment failed.
 * @param repositoryId The ID of the repository where the deployment occurred.
 * @param repositoryName The name of the repository where the deployment occurred.
 */
public record DeploymentFailurePayload(
    String username,
    String sourceBranch,
    String pullRequest,
    String environment,
    String repositoryId,
    String repositoryName
) implements EmailNotificationPayload {

  @Override
  public String template() {
    return "deployment-failure";
  }

  @Override
  public String subject() {
    return "🚨 Deployment failed – %s (%s)".formatted(repositoryName, environment);
  }

  @Override
  public NotificationPreference.Type type() {
    return NotificationPreference.Type.DEPLOYMENT_FAILED;
  }
}
