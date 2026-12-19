package de.tum.cit.aet.helios.heliosdeployment;

import de.tum.cit.aet.helios.environment.Environment;
import jakarta.persistence.LockModeType;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface HeliosDeploymentRepository extends JpaRepository<HeliosDeployment, Long> {

  /**
   * Take a pessimistic write lock on a deployment row to serialise concurrent approve/decline
   * calls. The transaction holding the lock is the only one that can transition this deployment's
   * approval state, so the GitHub API call is never made twice for the same deployment.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select d from HeliosDeployment d where d.id = :id")
  Optional<HeliosDeployment> findByIdForUpdate(@Param("id") Long id);

  Optional<HeliosDeployment> findTopByEnvironmentOrderByCreatedAtDesc(Environment environment);

  Optional<HeliosDeployment>
      findTopByBranchNameAndDeploymentMethodAndCreatedAtLessThanEqualOrderByCreatedAtDesc(
          String branchName, Environment.DeploymentMethod deploymentMethod,
          OffsetDateTime eventTime);

  Optional<HeliosDeployment> findTopByEnvironmentAndBranchNameOrderByCreatedAtDesc(
      Environment environment, String branchName);

  List<HeliosDeployment> findByEnvironmentAndDeploymentIdIsNull(Environment environment);

  @SuppressWarnings("checkstyle:MethodName")
  List<HeliosDeployment> findByPullRequest_IdAndDeploymentIdIsNullOrderByCreatedAtDesc(
      Long pullRequestId);

  @Query(
      "SELECT hd FROM HeliosDeployment hd "
          + "JOIN hd.environment e "
          + "JOIN e.repository r "
          + "WHERE r.id = :repositoryId "
          + "AND hd.branchName = :branchName "
          + "AND hd.deploymentId IS NULL "
          + "ORDER BY hd.createdAt DESC")
  List<HeliosDeployment> findByRepositoryIdAndBranchNameAndDeploymentIdIsNullOrderByCreatedAtDesc(
      @Param("repositoryId") Long repositoryId, @Param("branchName") String branchName);

  @Query(
      "SELECT hd FROM HeliosDeployment hd "
          + "JOIN hd.environment e "
          + "JOIN e.repository r "
          + "WHERE r.repositoryId = :repositoryId "
          + "AND hd.sourceBranchName = :sourceBranchName "
          + "AND (hd.deploymentId IS NULL OR hd.branchName <> hd.sourceBranchName) "
          + "ORDER BY hd.createdAt DESC")
  List<HeliosDeployment> findByRepositoryIdAndSourceBranchNameOrderByCreatedAtDesc(
      @Param("repositoryId") Long repositoryId,
      @Param("sourceBranchName") String sourceBranchName);

  Optional<HeliosDeployment> findByDeploymentId(Long deploymentId);

  Optional<HeliosDeployment> findByWorkflowRunId(Long workflowRunId);

  @Query(
      "SELECT new de.tum.cit.aet.helios.heliosdeployment.HeliosDeploymentWorkflowJobTimingMeta("
          + "hd.id, hd.workflowStartedAt, hd.status, hd.deployJobStartedAt, "
          + "hd.preDeployDurationSeconds, hd.deployDurationSeconds, hd.deploymentId, "
          + "hd.createdAt, workflow.id, config.deployJobName, wr.runStartedAt, wr.workflow.id) "
          + "FROM HeliosDeployment hd "
          + "JOIN hd.environment environment "
          + "LEFT JOIN environment.deploymentWorkflow workflow "
          + "LEFT JOIN DeploymentWorkflowConfig config ON config.workflow = workflow "
          + "LEFT JOIN WorkflowRun wr ON wr.id = hd.workflowRunId "
          + "WHERE hd.workflowRunId = :workflowRunId")
  Optional<HeliosDeploymentWorkflowJobTimingMeta> findWorkflowJobTimingMetaByWorkflowRunId(
      @Param("workflowRunId") Long workflowRunId);

  @Query(
      value =
          "SELECT PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY sub.pre_deploy_duration_seconds)"
              + " AS median_pre_deploy, "
              + "PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY sub.deploy_duration_seconds)"
              + " AS median_deploy "
              + "FROM ("
              + "  SELECT pre_deploy_duration_seconds, deploy_duration_seconds "
              + "  FROM helios_deployment "
              + "  WHERE environment_id = :environmentId "
              + "    AND deployment_method = :deploymentMethod "
              + "    AND status = 'DEPLOYMENT_SUCCESS' "
              + "    AND pre_deploy_duration_seconds IS NOT NULL "
              + "  ORDER BY created_at DESC "
              + "  LIMIT 15"
              + ") sub",
      nativeQuery = true)
  List<Object[]> findMedianDurationsByEnvironmentId(
      @Param("environmentId") Long environmentId,
      @Param("deploymentMethod") String deploymentMethod);

  /**
   * Finds deployments that are stuck in incomplete state for more than the specified duration.
   *
   * @param threshold Time threshold; deployments with statusUpdatedAt before this time
   * @return List of deployments stuck in incomplete state beyond the time threshold
   */
  @Query(
      "SELECT hd FROM HeliosDeployment hd "
          + "JOIN FETCH hd.environment e "
          + "JOIN FETCH e.repository r "
          + "WHERE hd.status IN ('IN_PROGRESS', 'WAITING', 'QUEUED') "
          + "AND hd.statusUpdatedAt < :threshold "
          + "AND hd.workflowRunId IS NOT NULL "
          + "AND hd.deploymentMethod <> 'AGENT'")
  List<HeliosDeployment> findStuckDeploymentsWithWorkflowRunId(
      @Param("threshold") OffsetDateTime threshold);

  @Query(
      "SELECT hd FROM HeliosDeployment hd "
          + "WHERE hd.status IN ('IN_PROGRESS', 'WAITING', 'QUEUED') "
          + "AND hd.statusUpdatedAt < :threshold "
          + "AND hd.deploymentId IS NULL "
          + "AND hd.workflowRunId IS NULL "
          + "AND hd.deploymentMethod <> 'AGENT'")
  List<HeliosDeployment> findStuckDeploymentsWithoutDeploymentIdAndWorkflowRunIdIsNull(
      @Param("threshold") OffsetDateTime threshold);

  /**
   * Claims the oldest queued agent deployment of the given environments. Only rows marked AGENT
   * are eligible: GitHub deployments pass through QUEUED too. The row lock with SKIP LOCKED makes
   * the claim exclusive under concurrency; must run inside a transaction. The environment ids must
   * not be empty.
   */
  @Query(
      value =
          "SELECT * FROM helios_deployment "
              + "WHERE status = 'QUEUED' AND deployment_method = 'AGENT' "
              + "AND environment_id IN (:environmentIds) "
              + "ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED",
      nativeQuery = true)
  Optional<HeliosDeployment> findNextQueuedForUpdate(
      @Param("environmentIds") Collection<Long> environmentIds);

  /** Ids of running agent deployments whose agent has not been in contact since the threshold. */
  @Query(
      "SELECT hd.id FROM HeliosDeployment hd JOIN hd.agent a "
          + "WHERE hd.status = 'IN_PROGRESS' "
          + "AND (a.lastSeenAt IS NULL OR a.lastSeenAt < :threshold)")
  List<Long> findIdsInProgressOfSilentAgents(@Param("threshold") OffsetDateTime threshold);

  /**
   * Locks the deployment if it is still running and its agent still silent. The conditions are
   * evaluated by the locking query itself, so they reflect what other transactions committed.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT hd FROM HeliosDeployment hd JOIN hd.agent a "
          + "WHERE hd.id = :id AND hd.status = 'IN_PROGRESS' "
          + "AND (a.lastSeenAt IS NULL OR a.lastSeenAt < :threshold)")
  Optional<HeliosDeployment> findSilentInProgressForUpdate(
      @Param("id") Long id, @Param("threshold") OffsetDateTime threshold);

  /** Locks the agent deployments the agent still holds as running. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT hd FROM HeliosDeployment hd "
          + "WHERE hd.agent.id = :agentId AND hd.status = 'IN_PROGRESS' "
          + "AND hd.deploymentMethod = 'AGENT'")
  List<HeliosDeployment> findInProgressOfAgentForUpdate(@Param("agentId") Long agentId);
}
