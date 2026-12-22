package de.tum.cit.aet.helios.notification;

import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.gitrepo.GitRepository;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.nats.NatsNotificationPublisherService;
import de.tum.cit.aet.helios.notification.email.DeploymentApprovalRequestPayload;
import de.tum.cit.aet.helios.notification.email.DeploymentFailurePayload;
import de.tum.cit.aet.helios.notification.email.EmailNotificationPayload;
import de.tum.cit.aet.helios.user.User;
import java.util.Collection;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.util.HtmlUtils;

/**
 * Emails about Helios Runner deployments: "approval needed" to the required reviewers and
 * "deployment failed" to the creator.
 *
 * <p>The payloads are built right away, in the caller's transaction, so lazy associations can
 * still be loaded. They are published only after that transaction commits, so a rolled-back
 * deploy or status change emails nobody. Without a transaction they are published at once. The
 * notification publisher applies the per-user gates (notifications enabled, notification email, staging
 * allow-list and the preference of the payload's type).
 *
 * <p>The notification module writes the values straight into HTML without escaping, so free-text
 * values are HTML-escaped here; numeric ids are not.
 */
@Log4j2
@Service
@RequiredArgsConstructor
public class DeploymentNotificationService {

  private final NatsNotificationPublisherService notificationPublisherService;
  private final EnvironmentRepository environmentRepository;

  /**
   * Sends {@link DeploymentApprovalRequestPayload} to each reviewer of a deployment that waits for
   * approval.
   *
   * @param deployment the deployment waiting for approval
   * @param reviewers the reviewers with a Helios user row; the caller records
   *     {@code emailSentAt} on their approval requests
   */
  public void notifyReviewers(HeliosDeployment deployment, Collection<User> reviewers) {
    if (reviewers.isEmpty()) {
      return;
    }
    Environment environment = managedEnvironmentOf(deployment);
    GitRepository repository = environment.getRepository();
    String creatorLogin =
        deployment.getCreator() != null ? deployment.getCreator().getLogin() : null;
    String branchName =
        deployment.getSourceBranchName() != null
            ? deployment.getSourceBranchName()
            : deployment.getBranchName();
    for (User reviewer : reviewers) {
      sendAfterCommit(
          reviewer,
          new DeploymentApprovalRequestPayload(
              escape(reviewer.getLogin()),
              escape(environment.getName()),
              escape(repository.getNameWithOwner()),
              repository.getRepositoryId().toString(),
              deployment.getId().toString(),
              escape(creatorLogin),
              escape(branchName),
              escape(deployment.getSha())));
    }
  }

  /**
   * Sends {@link DeploymentFailurePayload} to the creator of a deployment that just became
   * {@code FAILED}. Call it once, on the transition: every caller moves the deployment from
   * {@code IN_PROGRESS} to {@code FAILED} under its row lock, which happens at most once.
   *
   * @param deployment the failed deployment
   */
  public void notifyDeploymentFailed(HeliosDeployment deployment) {
    User creator = deployment.getCreator();
    if (creator == null) {
      log.info("Deployment {} has no creator; no failure email is sent.", deployment.getId());
      return;
    }
    Environment environment = managedEnvironmentOf(deployment);
    GitRepository repository = environment.getRepository();
    String pullRequest =
        deployment.getPullRequest() != null
            ? String.valueOf(deployment.getPullRequest().getNumber())
            : "";
    sendAfterCommit(
        creator,
        new DeploymentFailurePayload(
            escape(creator.getLogin()),
            escape(deployment.getBranchName()),
            pullRequest,
            escape(environment.getName()),
            repository.getRepositoryId().toString(),
            escape(repository.getNameWithOwner())));
  }

  /**
   * The deployment's environment from the current persistence context. A new deployment can
   * reference an environment loaded before its transaction began, whose lazy repository can no
   * longer be loaded.
   */
  private Environment managedEnvironmentOf(HeliosDeployment deployment) {
    Environment environment = deployment.getEnvironment();
    return environmentRepository.findById(environment.getId()).orElse(environment);
  }

  private void sendAfterCommit(User recipient, EmailNotificationPayload payload) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      notificationPublisherService.send(recipient, payload);
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            notificationPublisherService.send(recipient, payload);
          }
        });
  }

  private static String escape(String value) {
    return value != null ? HtmlUtils.htmlEscape(value) : "";
  }
}
