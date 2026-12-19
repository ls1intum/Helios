package de.tum.cit.aet.helios.deployment.approval;

import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import jakarta.persistence.LockModeType;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DeploymentApprovalRequestRepository
    extends JpaRepository<DeploymentApprovalRequest, Long> {

  List<DeploymentApprovalRequest> findByHeliosDeploymentAndState(
      HeliosDeployment heliosDeployment, DeploymentApprovalRequest.State state);

  List<DeploymentApprovalRequest> findByHeliosDeployment(HeliosDeployment heliosDeployment);

  Optional<DeploymentApprovalRequest> findByTokenHash(String tokenHash);

  /**
   * Take a pessimistic write lock on the deployment-approval row for the given reviewer. Used to
   * serialise approve/decline transactions for a single (deployment, reviewer) pair so the GitHub
   * call is not duplicated by concurrent clicks.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "select r from DeploymentApprovalRequest r where r.heliosDeployment.id = :deploymentId "
          + "and r.reviewerLogin = :reviewerLogin")
  Optional<DeploymentApprovalRequest> lockByDeploymentAndReviewerLogin(
      @Param("deploymentId") Long deploymentId, @Param("reviewerLogin") String reviewerLogin);

  /**
   * Outstanding requests for a reviewer in the given state, used by the in-app pending-approvals
   * list. Join-fetches everything the row's DTO touches (deployment, environment, repo, creator)
   * so the list renders without N+1 queries and remains correct even if any of those associations
   * is later switched to LAZY or {@code spring.jpa.open-in-view=false}.
   *
   * <p>The state is passed as a parameter rather than inlined as a JPQL enum literal — the
   * inlined form needs the non-portable nested-class {@code $} separator and is brittle to
   * Hibernate parser changes.
   */
  @Query(
      "select r from DeploymentApprovalRequest r "
          + "join fetch r.heliosDeployment d "
          + "left join fetch d.creator "
          + "join fetch d.environment e "
          + "join fetch e.repository "
          + "where r.reviewer.id = :reviewerId and r.state = :state "
          + "order by r.createdAt desc")
  List<DeploymentApprovalRequest> findByReviewerAndState(
      @Param("reviewerId") Long reviewerId,
      @Param("state") DeploymentApprovalRequest.State state);

  /**
   * Outstanding requests for a reviewer across multiple states, used by the in-app
   * pending-approvals list so it can surface both {@code PENDING} rows and {@code FAILED_AT_GITHUB}
   * rows. The latter represent a click that reached Helios but failed at GitHub (transient 5xx,
   * token exchange); they must reappear in the list so the reviewer can retry — otherwise the queue
   * looks empty while the deployment is still waiting on GitHub. Same join-fetch as
   * {@link #findByReviewerAndState} to keep the DTO mapping free of N+1 queries.
   */
  @Query(
      "select r from DeploymentApprovalRequest r "
          + "join fetch r.heliosDeployment d "
          + "left join fetch d.creator "
          + "join fetch d.environment e "
          + "join fetch e.repository "
          + "where r.reviewer.id = :reviewerId and r.state in :states "
          + "and r.createdAt >= :notBefore "
          + "order by r.createdAt desc")
  List<DeploymentApprovalRequest> findByReviewerAndStateIn(
      @Param("reviewerId") Long reviewerId,
      @Param("states") Collection<DeploymentApprovalRequest.State> states,
      @Param("notBefore") OffsetDateTime notBefore);

  /**
   * Attaches requests stored only by login to the reviewer's user row. Agent deployments record a
   * request for a required reviewer who has not signed in to Helios yet without a user; once they
   * have one, this makes those requests part of their pending-approvals list.
   *
   * @return the number of requests attached
   */
  @Modifying
  @Query(
      value =
          "update deployment_approval_request set reviewer_id = :reviewerId "
              + "where reviewer_id is null and lower(reviewer_login) = lower(:login)",
      nativeQuery = true)
  int attachUnassignedToReviewer(
      @Param("reviewerId") Long reviewerId, @Param("login") String login);

  /**
   * Flips every still-open request created before {@code cutoff} to {@code EXPIRED}. Such a
   * deployment has outlived GitHub's approval window and can no longer be decided, so the row is
   * archived instead of staying in the reviewer's list forever.
   *
   * @return the number of rows archived
   */
  @Modifying
  @Query(
      "update DeploymentApprovalRequest r set r.state = :expired, r.respondedAt = :now, "
          + "r.failureReason = :reason "
          + "where r.state in :openStates and r.createdAt < :cutoff")
  int expireOpenRequestsCreatedBefore(
      @Param("cutoff") OffsetDateTime cutoff,
      @Param("now") OffsetDateTime now,
      @Param("reason") String reason,
      @Param("expired") DeploymentApprovalRequest.State expired,
      @Param("openStates") Collection<DeploymentApprovalRequest.State> openStates);

  long countByReviewerIdAndState(Long reviewerId, DeploymentApprovalRequest.State state);
}
