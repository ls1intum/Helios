package de.tum.cit.aet.helios.deployment.approval;

import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentService;
import de.tum.cit.aet.helios.environment.EnvironmentService.ReviewerResolution;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeploymentRepository;
import de.tum.cit.aet.helios.permissions.TumIdentityPolicy;
import de.tum.cit.aet.helios.user.User;
import java.time.OffsetDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Handles a logged-in Helios user explicitly approving or declining a Helios Runner deployment
 * that's waiting on required reviewers (the in-app pending-approvals UI). The decision is recorded
 * in Helios only; reviewers are resolved from the environment's GitHub protection rules.
 *
 * <p>Concurrency: the deployment row is pessimistically locked while the decision is recorded so
 * two reviewers clicking Approve at the same instant cannot both succeed. The loser sees a 409
 * Conflict; the UI then refreshes to show "already handled".
 */
@Log4j2
@Service
@RequiredArgsConstructor
public class DeploymentReviewActionService {

  static final String STARTED_THROUGH_GITHUB_MESSAGE =
      "This deployment was started through GitHub before Helios 2.0.0 and can no longer be "
          + "reviewed in Helios.";

  private final HeliosDeploymentRepository heliosDeploymentRepository;
  private final DeploymentApprovalRequestRepository approvalRequestRepository;
  private final EnvironmentService environmentService;

  /** Deployments may only be reviewed by holders of {@code ROLE_TUM} when required. */
  private final TumIdentityPolicy tumIdentityPolicy;

  @Transactional
  public DeploymentApprovalRequest approveAsCurrentUser(Long heliosDeploymentId, User currentUser) {
    return review(heliosDeploymentId, currentUser, true);
  }

  @Transactional
  public DeploymentApprovalRequest declineAsCurrentUser(Long heliosDeploymentId, User currentUser) {
    return review(heliosDeploymentId, currentUser, false);
  }

  /**
   * Validates the caller is an eligible required reviewer, then approves or declines the deployment
   * and records the audit outcome.
   *
   * @param approve {@code true} for approval, {@code false} for decline
   */
  private DeploymentApprovalRequest review(
      Long heliosDeploymentId, User currentUser, boolean approve) {

    if (currentUser == null || currentUser.getLogin() == null) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "No authenticated user.");
    }
    String currentLogin = currentUser.getLogin();

    HeliosDeployment deployment =
        heliosDeploymentRepository
            .findByIdForUpdate(heliosDeploymentId)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Deployment not found: " + heliosDeploymentId));

    if (!deployment.isAgentDeployment()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, STARTED_THROUGH_GITHUB_MESSAGE);
    }
    Environment environment = deployment.getEnvironment();

    List<DeploymentApprovalRequest> existing =
        approvalRequestRepository.findByHeliosDeployment(deployment);
    if (existing.stream().anyMatch(DeploymentReviewActionService::isTerminallyResolved)) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "This deployment has already been resolved.");
    }

    ReviewerResolution reviewers =
        environmentService
            .resolveReviewers(environment.getId())
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "This environment has no required-reviewer rule; nothing to approve."));

    // Only the current explicit reviewer list counts (a reviewer removed since queue time must not
    // act through a stale row).
    if (!reviewers.userLogins().contains(currentLogin)) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "You are not a required reviewer for this environment.");
    }
    if (reviewers.preventSelfReview()
        && deployment.getCreator() != null
        && currentLogin.equals(deployment.getCreator().getLogin())) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Self-review is prevented for this environment.");
    }

    return reviewAgentDeployment(deployment, existing, currentUser, approve);
  }

  /**
   * The decision lives purely in Helios: approve releases the job to the agents (QUEUED), decline
   * cancels it. Eligibility, self-review and the already-resolved checks have run in {@link
   * #review} before this is reached.
   */
  private DeploymentApprovalRequest reviewAgentDeployment(
      HeliosDeployment deployment,
      List<DeploymentApprovalRequest> existing,
      User currentUser,
      boolean approve) {
    if (tumIdentityPolicy.isRequired() && !hasAuthority(TumIdentityPolicy.TUM_AUTHORITY)) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Only TUM members can review agent deployments.");
    }
    if (deployment.getStatus() != HeliosDeployment.Status.WAITING) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "This deployment is no longer waiting for approval.");
    }

    final OffsetDateTime now = OffsetDateTime.now();
    DeploymentApprovalRequest reviewerRow = findOrCreateForReviewer(deployment, currentUser);
    if (reviewerRow.getReviewer() == null) {
      reviewerRow.setReviewer(currentUser);
    }
    reviewerRow.setState(
        approve
            ? DeploymentApprovalRequest.State.APPROVED
            : DeploymentApprovalRequest.State.DECLINED);
    reviewerRow.setVia(DeploymentApprovalRequest.Via.IN_APP);
    reviewerRow.setRespondedAt(now);
    approvalRequestRepository.save(reviewerRow);

    consumeSiblingPendingRows(existing, reviewerRow.getId());

    // A declined deployment is only moved to a terminal status; the environment lock is left as
    // it is.
    deployment.setStatus(
        approve ? HeliosDeployment.Status.QUEUED : HeliosDeployment.Status.CANCELLED);
    deployment.setStatusUpdatedAt(now);
    heliosDeploymentRepository.save(deployment);

    log.info(
        "Agent deployment {} {} by @{} via Helios.",
        deployment.getId(),
        approve ? "approved" : "declined",
        currentUser.getLogin());
    return reviewerRow;
  }

  private static boolean hasAuthority(String authority) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication != null
        && authentication.getAuthorities().stream()
            .anyMatch(a -> authority.equals(a.getAuthority()));
  }

  private DeploymentApprovalRequest findOrCreateForReviewer(
      HeliosDeployment deployment, User reviewer) {
    return approvalRequestRepository
        .lockByDeploymentAndReviewerLogin(deployment.getId(), reviewer.getLogin())
        .orElseGet(
            () -> {
              DeploymentApprovalRequest row = new DeploymentApprovalRequest();
              row.setHeliosDeployment(deployment);
              row.setReviewer(reviewer);
              row.setReviewerLogin(reviewer.getLogin());
              row.setState(DeploymentApprovalRequest.State.PENDING);
              // expiresAt stays null — no TTL semantics for in-app clicks.
              return row;
            });
  }

  private void consumeSiblingPendingRows(
      List<DeploymentApprovalRequest> existingRows, Long winningRowId) {
    for (DeploymentApprovalRequest sibling : existingRows) {
      if (sibling.getId() != null && sibling.getId().equals(winningRowId)) {
        continue;
      }
      if (sibling.getState() == DeploymentApprovalRequest.State.PENDING) {
        sibling.setState(DeploymentApprovalRequest.State.CONSUMED_BY_OTHER);
        sibling.setRespondedAt(OffsetDateTime.now());
        approvalRequestRepository.save(sibling);
      }
    }
  }

  private static boolean isTerminallyResolved(DeploymentApprovalRequest r) {
    return r.getState() == DeploymentApprovalRequest.State.APPROVED
        || r.getState() == DeploymentApprovalRequest.State.DECLINED;
  }
}
