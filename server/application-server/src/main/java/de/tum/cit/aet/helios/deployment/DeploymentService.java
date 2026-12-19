package de.tum.cit.aet.helios.deployment;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.tum.cit.aet.helios.agent.Agent;
import de.tum.cit.aet.helios.agent.AgentJobService;
import de.tum.cit.aet.helios.agent.AgentRepository;
import de.tum.cit.aet.helios.auth.AuthService;
import de.tum.cit.aet.helios.deployment.approval.DeploymentApprovalRequest;
import de.tum.cit.aet.helios.deployment.approval.DeploymentApprovalRequestRepository;
import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentLockHistory;
import de.tum.cit.aet.helios.environment.EnvironmentLockHistoryRepository;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.environment.EnvironmentService;
import de.tum.cit.aet.helios.environment.PlaybookLocation;
import de.tum.cit.aet.helios.filters.RepositoryContext;
import de.tum.cit.aet.helios.github.GitHubService;
import de.tum.cit.aet.helios.github.WorkflowDispatchResult;
import de.tum.cit.aet.helios.gitrepo.GitRepoRepository;
import de.tum.cit.aet.helios.gitrepo.GitRepository;
import de.tum.cit.aet.helios.heliosdeployment.DeploymentLogChunk;
import de.tum.cit.aet.helios.heliosdeployment.DeploymentLogChunkRepository;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeploymentRepository;
import de.tum.cit.aet.helios.permissions.TumIdentityPolicy;
import de.tum.cit.aet.helios.pullrequest.PullRequest;
import de.tum.cit.aet.helios.pullrequest.PullRequestRepository;
import de.tum.cit.aet.helios.user.UserRepository;
import de.tum.cit.aet.helios.workflow.Workflow;
import de.tum.cit.aet.helios.workflow.WorkflowRunRepository;
import jakarta.persistence.EntityNotFoundException;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Log4j2
@Service
@RequiredArgsConstructor
public class DeploymentService {

  private static final Pattern COMMIT_SHA_PATTERN = Pattern.compile("^[0-9a-f]{40}$");

  private static final String COMPLETED_WORKFLOW_RUN_CANCELLATION_MESSAGE =
      "cannot cancel a workflow run that is completed";

  private final DeploymentRepository deploymentRepository;
  private final GitHubService gitHubService;
  private final EnvironmentService environmentService;
  private final AuthService authService;
  private final HeliosDeploymentRepository heliosDeploymentRepository;
  private final EnvironmentLockHistoryRepository lockHistoryRepository;
  private final EnvironmentRepository environmentRepository;
  private final PullRequestRepository pullRequestRepository;
  private final GitRepoRepository gitRepoRepository;
  private final HeliosDeploymentWorkflowRunSyncService heliosDeploymentWorkflowRunSyncService;
  private final WorkflowRunRepository workflowRunRepository;
  private final AgentRepository agentRepository;
  private final DeploymentApprovalRequestRepository approvalRequestRepository;
  private final UserRepository userRepository;
  private final DeploymentLogChunkRepository logChunkRepository;
  private final TumIdentityPolicy tumIdentityPolicy;
  private final TransactionTemplate transactionTemplate;

  public Optional<DeploymentDto> getDeploymentById(Long id) {
    Long repositoryId = RepositoryContext.getRepositoryId();
    Optional<Deployment> deployment =
        repositoryId == null
            ? Optional.empty()
            : deploymentRepository.findByIdAndRepositoryRepositoryId(id, repositoryId);
    return deployment.map(DeploymentDto::fromDeployment);
  }

  public List<DeploymentDto> getAllDeployments() {
    Long repositoryId = RepositoryContext.getRepositoryId();
    if (repositoryId == null) {
      return List.of();
    }
    return deploymentRepository.findByRepositoryRepositoryIdOrderByCreatedAtDesc(repositoryId)
        .stream()
        .map(DeploymentDto::fromDeployment)
        .collect(Collectors.toList());
  }

  // Deployments/activity are keyed only by environment id; scope to the current repository so a
  // foreign environment id cannot surface another repository's deployment data (the removed
  // gitRepositoryFilter used to enforce this on the derived Deployment queries).
  private boolean environmentInCurrentRepository(Long environmentId) {
    Long repositoryId = RepositoryContext.getRepositoryId();
    return repositoryId != null
        && environmentRepository
            .findByIdAndRepositoryRepositoryId(environmentId, repositoryId)
            .isPresent();
  }

  public List<DeploymentDto> getDeploymentsByEnvironmentId(Long environmentId) {
    if (!environmentInCurrentRepository(environmentId)) {
      return List.of();
    }
    return deploymentRepository.findByEnvironmentIdOrderByCreatedAtDesc(environmentId).stream()
        .map(DeploymentDto::fromDeployment)
        .collect(Collectors.toList());
  }

  public Optional<DeploymentDto> getLatestDeploymentByEnvironmentId(Long environmentId) {
    if (!environmentInCurrentRepository(environmentId)) {
      return Optional.empty();
    }
    return deploymentRepository
        .findFirstByEnvironmentIdOrderByCreatedAtDesc(environmentId)
        .map(DeploymentDto::fromDeployment);
  }

  public void deployToEnvironment(DeployRequest deployRequest) {
    validateDeployRequest(deployRequest);
    final Environment environment =
        loadEnvironmentWithDeployPermission(deployRequest.environmentId());
    // The method the request is validated for; the row lock refuses the deploy if it changed.
    final Environment.DeploymentMethod method = environment.getDeploymentMethod();
    if (method == Environment.DeploymentMethod.AGENT) {
      // Refuse before locking so a rejected request never leaves the environment locked.
      final AgentDeployPlan plan = validateAgentDeployRequest(environment, deployRequest);
      withEnvironmentRowLock(
          environment.getId(),
          method,
          () -> {
            queueAgentDeployment(lockEnvironment(environment), deployRequest, plan);
            return null;
          });
      return;
    }
    // Set the PR associated with the deployment
    Optional<PullRequest> optionalPullRequest =
        pullRequestRepository.findOpenPrByBranchNameOrSha(
            RepositoryContext.getRepositoryId(),
            deployRequest.branchName(),
            deployRequest.commitSha());

    GitHubDeployStart start =
        withEnvironmentRowLock(
            environment.getId(),
            method,
            () -> {
              Environment target = lockEnvironment(environment);
              Workflow deploymentWorkflow = target.getDeploymentWorkflow();
              if (deploymentWorkflow == null) {
                throw new NoSuchElementException(
                    "No deployment workflow found for environment " + target.getName());
              }
              return new GitHubDeployStart(
                  target,
                  deploymentWorkflow,
                  createHeliosDeployment(
                      target,
                      deployRequest,
                      optionalPullRequest,
                      HeliosDeployment.Status.WAITING,
                      null));
            });
    Map<String, Object> workflowParams = createWorkflowParams(deployRequest, start.environment());

    // Outside the transaction: the row lock is not held during the call to GitHub.
    dispatchWorkflow(
        start.environment(),
        start.workflow(),
        deployRequest,
        workflowParams,
        start.deployment());
  }

  /** What the locked part of a GitHub deploy hands to the workflow dispatch. */
  private record GitHubDeployStart(
      Environment environment, Workflow workflow, HeliosDeployment deployment) {}

  /**
   * Runs {@code create} in a transaction holding the environment's row lock, which a change of the
   * deployment method takes as well. Either the change waits and then sees the new deployment as
   * active, or the deployment waits and is refused because the method it was validated for changed.
   * {@code create} also takes the application-level lock of a test environment, so a refusal or a
   * failure while creating leaves that lock unset.
   */
  private <T> T withEnvironmentRowLock(
      Long environmentId, Environment.DeploymentMethod validatedMethod, Supplier<T> create) {
    return transactionTemplate.execute(
        status -> {
          environmentRepository
              .lockIfDeploymentMethod(environmentId, validatedMethod)
              .orElseThrow(
                  () ->
                      new ResponseStatusException(
                          HttpStatus.CONFLICT,
                          "The deployment method of this environment changed. Please try again."));
          return create.get();
        });
  }

  private void validateDeployRequest(DeployRequest deployRequest) {
    if (deployRequest.environmentId() == null || deployRequest.commitSha() == null) {
      throw new DeploymentException("Environment ID and commit sha must not be null");
    }
  }

  // The type lookup is scoped to the current repository; the deployment method (which decides
  // whether a linked TUM identity is needed) comes from the loaded environment.
  private Environment loadEnvironmentWithDeployPermission(Long environmentId) {
    Environment.Type environmentType =
        this.environmentService
            .getEnvironmentTypeById(environmentId)
            .orElseThrow(() -> new DeploymentException("Environment not found"));
    Environment environment = loadEnvironment(environmentId);

    if (!canDeployToEnvironment(environmentType, environment.getDeploymentMethod())) {
      throw new SecurityException("Insufficient permissions to deploy to this environment");
    }
    return environment;
  }

  private Environment loadEnvironment(Long environmentId) {
    return environmentRepository
        .findById(environmentId)
        .orElseThrow(() -> new DeploymentException("Environment not found"));
  }

  /**
   * What validation of an agent deploy resolved: the reviewers and the playbook location, which
   * is resolved once so the snapshot is exactly the location that was checked.
   */
  private record AgentDeployPlan(
      Optional<EnvironmentService.ReviewerResolution> reviewers, PlaybookLocation playbook) {}

  private AgentDeployPlan validateAgentDeployRequest(
      Environment environment, DeployRequest deployRequest) {
    boolean hasEnabledAgent =
        agentRepository.findByEnvironmentId(environment.getId()).stream()
            .anyMatch(Agent::isEnabled);
    if (!hasEnabledAgent) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "No agent is assigned to this environment");
    }
    if (!COMMIT_SHA_PATTERN.matcher(deployRequest.commitSha()).matches()) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "The commit sha must be a full 40-character lowercase hex sha.");
    }
    PlaybookLocation playbook =
        environmentService
            .effectivePlaybook(environment)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "No Ansible playbook is configured for this environment. Set one in "
                            + "Setup Helios Runner or on the environment."));
    // Approvals for agent deployments are recorded in Helios, so each reviewer needs a row.
    // Team-only rules cannot be expanded to members yet, so they are refused up front. So is a
    // rule that would leave nobody able to approve (the only reviewer is the creator and
    // self-review is prevented), because the deployment would stay WAITING forever.
    Optional<EnvironmentService.ReviewerResolution> reviewers =
        environmentService.resolveReviewers(environment.getId());
    if (reviewers.isPresent()) {
      EnvironmentService.ReviewerResolution resolution = reviewers.get();
      if (resolution.userLogins().isEmpty()) {
        throw new ResponseStatusException(
            HttpStatus.CONFLICT,
            "Required reviewers must be explicit users for agent environments.");
      }
      var creator = authService.getUserFromGithubId();
      String creatorLogin = creator != null ? creator.getLogin() : null;
      boolean anyEligible =
          resolution.userLogins().stream()
              .anyMatch(login -> !resolution.preventSelfReview() || !login.equals(creatorLogin));
      if (!anyEligible) {
        throw new ResponseStatusException(
            HttpStatus.CONFLICT,
            "No eligible reviewer: self-review is prevented and you are the only required "
                + "reviewer.");
      }
    }
    return new AgentDeployPlan(reviewers, playbook);
  }

  private void queueAgentDeployment(
      Environment environment,
      DeployRequest deployRequest,
      AgentDeployPlan plan) {
    Optional<EnvironmentService.ReviewerResolution> reviewers = plan.reviewers();
    Optional<PullRequest> optionalPullRequest =
        pullRequestRepository.findOpenPrByBranchNameOrSha(
            RepositoryContext.getRepositoryId(),
            deployRequest.branchName(),
            deployRequest.commitSha());

    // Agents claim QUEUED only; WAITING holds the job until it is approved (reviewers required).
    HeliosDeployment.Status initialStatus =
        reviewers.isPresent() ? HeliosDeployment.Status.WAITING : HeliosDeployment.Status.QUEUED;
    HeliosDeployment created =
        createHeliosDeployment(
            environment, deployRequest, optionalPullRequest, initialStatus, plan.playbook());
    reviewers.ifPresent(resolution -> createPendingApprovals(created, resolution));
    environmentService.markStatusAsChanged(environment);
  }

  private void createPendingApprovals(
      HeliosDeployment deployment, EnvironmentService.ReviewerResolution reviewers) {
    String creatorLogin =
        deployment.getCreator() != null ? deployment.getCreator().getLogin() : null;
    for (String reviewerLogin : reviewers.userLogins()) {
      if (reviewers.preventSelfReview() && reviewerLogin.equals(creatorLogin)) {
        continue;
      }
      DeploymentApprovalRequest row = new DeploymentApprovalRequest();
      row.setHeliosDeployment(deployment);
      row.setReviewerLogin(reviewerLogin);
      row.setReviewer(userRepository.findByLoginIgnoreCase(reviewerLogin).orElse(null));
      row.setState(DeploymentApprovalRequest.State.PENDING);
      approvalRequestRepository.save(row);
    }
  }

  private Environment lockEnvironment(Environment environment) {
    // Only attempt to lock if it's a test environment
    if (environment.getType() == Environment.Type.TEST) {
      environment =
          this.environmentService
              .lockEnvironment(environment.getId())
              .orElseThrow(() -> new DeploymentException("Environment was already locked"));
    }

    if (!canRedeploy(environment, 20)) {
      throw new DeploymentException("Deployment is still in progress, please wait.");
    }

    return environment;
  }

  private HeliosDeployment createHeliosDeployment(
      Environment environment,
      DeployRequest deployRequest,
      Optional<PullRequest> optionalPullRequest,
      HeliosDeployment.Status initialStatus,
      PlaybookLocation playbook) {
    HeliosDeployment heliosDeployment = new HeliosDeployment();
    heliosDeployment.setEnvironment(environment);
    heliosDeployment.setUser(authService.getUserId());
    heliosDeployment.setStatus(initialStatus);
    heliosDeployment.setDeploymentMethod(environment.getDeploymentMethod());
    if (playbook != null) {
      // Snapshot: a later change of the override or project default leaves this job unchanged.
      heliosDeployment.setPlaybookRepository(playbook.repository());
      heliosDeployment.setPlaybookBranch(playbook.branch());
      heliosDeployment.setPlaybookPath(playbook.path());
    }
    // An agent deployment runs no workflow, so it records the requested branch.
    heliosDeployment.setBranchName(
        environment.getDeploymentMethod() == Environment.DeploymentMethod.AGENT
            ? deployRequest.branchName()
            : this.getDeploymentWorkflowBranch(environment, deployRequest));
    heliosDeployment.setSourceBranchName(deployRequest.branchName());
    heliosDeployment.setSha(deployRequest.commitSha());
    heliosDeployment.setCreator(authService.getUserFromGithubId());
    heliosDeployment.setPullRequest(optionalPullRequest.orElse(null));
    return heliosDeploymentRepository.saveAndFlush(heliosDeployment);
  }

  private Map<String, Object> createWorkflowParams(
      DeployRequest deployRequest, Environment environment) {
    Map<String, Object> workflowParams = new HashMap<>();

    workflowParams.put("branch_name", deployRequest.branchName());
    workflowParams.put("environment_name", environment.getName());
    workflowParams.put("commit_sha", deployRequest.commitSha());
    workflowParams.put("triggered_by", authService.getPreferredUsername());

    return workflowParams;
  }

  /**
   * Whether the current user may deploy to (and cancel deployments of) an environment. Agent
   * environments additionally require a linked TUM identity unless {@code
   * helios.deployment.require-tum} is off, so a GitHub credential alone cannot deploy there.
   */
  public boolean canDeployToEnvironment(
      Environment.Type environmentType, Environment.DeploymentMethod deploymentMethod) {
    if (deploymentMethod == Environment.DeploymentMethod.AGENT
        && tumIdentityPolicy.isRequired()
        && !authService.hasRole(TumIdentityPolicy.TUM_AUTHORITY)) {
      return false;
    }
    if (null != environmentType) {
      switch (environmentType) {
        case PRODUCTION -> {
          return authService.hasRole("ROLE_ADMIN");
        }
        case STAGING, TEST -> {
          return authService.hasRole("ROLE_WRITE")
              || authService.hasRole("ROLE_MAINTAINER")
              || authService.hasRole("ROLE_ADMIN");
        }
        default -> {}
      }
    }
    return false;
  }

  private String getDeploymentWorkflowBranch(Environment environment, DeployRequest deployRequest) {
    String workflowBranch = environment.getDeploymentWorkflowBranch();
    if (workflowBranch == null || workflowBranch.trim().isEmpty()) {
      workflowBranch = deployRequest.branchName();
    }
    return workflowBranch;
  }

  private void dispatchWorkflow(
      Environment environment,
      Workflow deploymentWorkflow,
      DeployRequest deployRequest,
      Map<String, Object> workflowParams,
      HeliosDeployment heliosDeployment) {
    heliosDeployment.setWorkflowParams(workflowParams);
    heliosDeploymentRepository.save(heliosDeployment);

    try {
      WorkflowDispatchResult dispatchResult =
          this.gitHubService.dispatchWorkflow(
              environment.getRepository().getNameWithOwner(),
              deploymentWorkflow.getFileNameWithExtension(),
              this.getDeploymentWorkflowBranch(environment, deployRequest),
              workflowParams);

      if (dispatchResult != null && dispatchResult.workflowRunId() != null) {
        heliosDeployment.setWorkflowRunId(dispatchResult.workflowRunId());
        heliosDeployment.setWorkflowRunHtmlUrl(dispatchResult.htmlUrl());
        heliosDeploymentRepository.save(heliosDeployment);
      }

      this.environmentService.markStatusAsChanged(environment);
    } catch (IOException e) {
      heliosDeployment.setStatus(HeliosDeployment.Status.IO_ERROR);
      heliosDeploymentRepository.save(heliosDeployment);

      // Pass through the detailed GitHub error message
      throw new DeploymentException(e.getMessage(), e);
    }
  }

  // TODO: Move this to a more appropriate location
  //  since we have the same code in two places
  //  below method (DeploymentService) & canUnlock method in EnvironmentService
  private boolean canRedeploy(Environment environment, long timeoutMinutes) {
    // Fetch the most recent deployment for the environment
    Optional<HeliosDeployment> latestDeployment =
        heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment);

    if (latestDeployment.isEmpty()) {
      // No prior deployments, safe to deploy
      return true;
    }

    HeliosDeployment deployment = latestDeployment.get();

    // Allow redeployment if the previous deployment failed
    if (deployment.getStatus() == HeliosDeployment.Status.FAILED
        || deployment.getStatus() == HeliosDeployment.Status.IO_ERROR
        || deployment.getStatus() == HeliosDeployment.Status.UNKNOWN
        || deployment.getStatus() == HeliosDeployment.Status.CANCELLED) {
      return true;
    }

    // Agent jobs end only by the agent's report or the agent silence timeout: a live, queued or
    // awaiting-approval job always blocks and is never flipped to UNKNOWN here. The deployment's
    // own marker decides, not the environment's current method.
    if (deployment.isAgentDeployment()) {
      return deployment.getStatus() != HeliosDeployment.Status.IN_PROGRESS
          && deployment.getStatus() != HeliosDeployment.Status.WAITING
          && deployment.getStatus() != HeliosDeployment.Status.QUEUED;
    }

    // Check if timeout has elapsed
    if (deployment.getStatus() == HeliosDeployment.Status.IN_PROGRESS
        || deployment.getStatus() == HeliosDeployment.Status.WAITING
        || deployment.getStatus() == HeliosDeployment.Status.QUEUED) {
      OffsetDateTime now = OffsetDateTime.now();
      if (deployment.getStatusUpdatedAt().plusMinutes(timeoutMinutes).isAfter(now)) {
        return false;
      }

      deployment.setStatus(HeliosDeployment.Status.UNKNOWN);
      heliosDeploymentRepository.save(deployment);
    }
    return true;
  }

  /**
   * Retrieves and combines activity history for a specific environment, including deployments,
   * lock/unlock events, and potential Helios deployments, sorted chronologically descending.
   *
   * <p>The method aggregates data from three sources:
   *
   * <ol>
   *   <li><b>Real Deployments</b> - Fetches deployments from the deployment repository, converts
   *       them to DTOs, and sorts by creation time descending
   *   <li><b>Lock History</b> - Retrieves environment lock events and generates paired LOCK/UNLOCK
   *       events when applicable, converting them to DTOs
   *   <li><b>Helios Deployment</b> - Conditionally adds the Helios deployments if it's not matched
   *       with deployment records
   * </ol>
   *
   * <p>The final combined list is sorted by timestamp descending, with null timestamps placed last.
   *
   * @param environmentId The ID of the environment to fetch history for
   * @return Combined list of {@link ActivityHistoryDto} objects representing all activity, sorted
   *     by timestamp descending. Returns empty list if no activities found.
   * @implNote Special handling for Helios deployments:
   *     <ul>
   *       <li>Helios deployments are only added if they represent the latest deployment activity
   *       <li>Will not duplicate if already present in deployment records
   *       <li>Requires separate environment lookup to verify deployment recency
   *     </ul>
   */
  public List<ActivityHistoryDto> getActivityHistoryByEnvironmentId(Long environmentId) {
    if (!environmentInCurrentRepository(environmentId)) {
      return List.of();
    }
    // 1) Real deployments
    List<ActivityHistoryDto> deploymentDtos =
        deploymentRepository.findByEnvironmentIdOrderByCreatedAtDesc(environmentId).stream()
            .map(ActivityHistoryDto::fromDeployment)
            .toList();

    // 3) Lock history (lock/unlock)
    List<EnvironmentLockHistory> lockHistories =
        lockHistoryRepository.findLockHistoriesByEnvironment(environmentId);
    List<ActivityHistoryDto> lockDtos =
        lockHistories.stream()
            .flatMap(
                lock -> {
                  ActivityHistoryDto lockEvent =
                      ActivityHistoryDto.fromEnvironmentLockHistory("LOCK_EVENT", lock);
                  if (lock.getUnlockedAt() != null) {
                    ActivityHistoryDto unlockEvent =
                        ActivityHistoryDto.fromEnvironmentLockHistory("UNLOCK_EVENT", lock);
                    return Stream.of(lockEvent, unlockEvent);
                  } else {
                    return Stream.of(lockEvent);
                  }
                })
            .toList();

    // 4) Combine the lists
    List<ActivityHistoryDto> combined = new ArrayList<>();
    combined.addAll(deploymentDtos);
    combined.addAll(lockDtos);

    // 4a) Add heliosDeployment for latest deployment (deployment webhook not yet received) and all
    // the failed deployments
    var environment = environmentRepository.findById(environmentId).orElse(null);
    if (environment != null) {
      List<HeliosDeployment> heliosDeployments =
          heliosDeploymentRepository.findByEnvironmentAndDeploymentIdIsNull(environment);
      for (HeliosDeployment heliosDeployment : heliosDeployments) {
        ActivityHistoryDto heliosDto = ActivityHistoryDto.fromHeliosDeployment(heliosDeployment);
        combined.add(heliosDto);
      }
    }

    // 5) Sort by timestamp descending
    return ActivityHistoryDto.sortActivityHistoryDtosByTimestampDesc(combined);
  }

  /**
   * Retrieves deployment activity history for a specific pull request.
   *
   * <p>Combines completed deployments (from GitHub webhook) with Helios deployments
   * that are not yet linked to a Deployment record, sorted by timestamp descending.
   *
   * @param pullRequestId The ID of the pull request to fetch deployment history for
   * @return Combined list of {@link ActivityHistoryDto} for the PR, sorted by timestamp
   *     descending
   * @throws EntityNotFoundException if the pull request does not exist
   */
  public List<ActivityHistoryDto> getActivityHistoryByPullRequestId(Long pullRequestId) {
    if (pullRequestRepository
        .findByIdAndRepositoryRepositoryId(pullRequestId, RepositoryContext.getRepositoryId())
        .isEmpty()) {
      throw new EntityNotFoundException("Pull request not found with id: " + pullRequestId);
    }

    List<ActivityHistoryDto> combined = new ArrayList<>();

    List<ActivityHistoryDto> deploymentDtos =
        deploymentRepository.findByPullRequest_IdOrderByCreatedAtDesc(pullRequestId).stream()
            .map(ActivityHistoryDto::fromDeployment)
            .toList();
    combined.addAll(deploymentDtos);

    List<ActivityHistoryDto> heliosDeploymentDtos =
        heliosDeploymentRepository.findByPullRequest_IdAndDeploymentIdIsNullOrderByCreatedAtDesc(
                pullRequestId)
            .stream()
            .map(ActivityHistoryDto::fromHeliosDeployment)
            .toList();
    combined.addAll(heliosDeploymentDtos);

    return ActivityHistoryDto.sortActivityHistoryDtosByTimestampDesc(combined);
  }

  /**
   * Retrieves deployment activity history for a specific branch in a repository.
   *
   * <p>Combines completed deployments (from GitHub webhook, matched by ref) with Helios
   * deployments that are not yet linked to a Deployment record, sorted by timestamp descending.
   *
   * @param repositoryId The ID of the repository
   * @param branchName The name of the branch (e.g. "main", "feature/foo")
   * @return Combined list of {@link ActivityHistoryDto} for the branch, sorted by timestamp
   *     descending
   */
  public List<ActivityHistoryDto> getActivityHistoryByRepositoryIdAndBranchName(
      Long repositoryId, String branchName) {
    List<ActivityHistoryDto> combined = new ArrayList<>();

    List<ActivityHistoryDto> deploymentDtos =
        deploymentRepository
            .findByRepositoryRepositoryIdAndRefOrderByCreatedAtDesc(repositoryId, branchName)
            .stream()
            .map(ActivityHistoryDto::fromDeployment)
            .toList();
    combined.addAll(deploymentDtos);

    List<ActivityHistoryDto> heliosDeploymentDtos =
        heliosDeploymentRepository
            .findByRepositoryIdAndSourceBranchNameOrderByCreatedAtDesc(repositoryId, branchName)
            .stream()
            .map(ActivityHistoryDto::fromHeliosDeployment)
            .toList();
    combined.addAll(heliosDeploymentDtos);

    return ActivityHistoryDto.sortActivityHistoryDtosByTimestampDesc(combined);
  }

  /**
   * Cancels an ongoing deployment by stopping its associated GitHub workflow run.
   *
   * @param cancelRequest The request containing the workflow run ID to cancel
   * @return Basic success message
   * @throws DeploymentException if the deployment cannot be canceled
   */
  public String cancelDeployment(CancelDeploymentRequest cancelRequest) {
    Long workflowRunId = cancelRequest.workflowRunId();

    try {
      // We need to find a GitHub repository where we have permission to make API calls
      // Use the current repository context if available
      Long repositoryId = RepositoryContext.getRepositoryId();
      GitRepository repository =
          gitRepoRepository
              .findById(repositoryId)
              .orElseThrow(() -> new DeploymentException("Repository not found in context"));

      String repoNameWithOwner = repository.getNameWithOwner();

      // Call GitHub to cancel the workflow
      gitHubService.cancelWorkflowRun(repoNameWithOwner, workflowRunId);

      // Immediately mark the HeliosDeployment as cancelled so the UI disables the cancel button
      // right away, without waiting for the webhook to arrive.
      heliosDeploymentRepository.findByWorkflowRunId(workflowRunId)
          .ifPresent(heliosDeployment -> {
            heliosDeployment.setStatus(HeliosDeployment.Status.CANCELLED);
            heliosDeploymentRepository.save(heliosDeployment);
          });

      return "Workflow cancellation request sent successfully";
    } catch (IOException e) {
      if (isCompletedWorkflowRunCancellationError(e)
          && syncTerminalWorkflowRunStateAfterFailedCancellation(workflowRunId)) {
        return "Workflow run already completed; deployment status synchronized from GitHub";
      }
      throw new DeploymentException(e.getMessage(), e);
    }
  }

  /**
   * Cancels an agent deployment. Agents claim only QUEUED rows, so QUEUED and WAITING deployments
   * are cancelled right here; an IN_PROGRESS one is flagged and the agent reports CANCELLED when
   * it notices. As on the GitHub path, the environment lock is left as it is.
   *
   * @throws ResponseStatusException 404 for a deployment of another repository, 409 when the
   *     deployment is not an agent deployment or already reached a terminal state
   */
  @Transactional
  public void cancelAgentDeployment(Long heliosDeploymentId) {
    HeliosDeployment deployment =
        heliosDeploymentRepository
            .findByIdForUpdate(heliosDeploymentId)
            .filter(this::belongsToCurrentRepository)
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Deployment not found"));
    if (!deployment.isAgentDeployment()) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Only deployments to agent environments can be cancelled here");
    }
    if (!canDeployToEnvironment(
        deployment.getEnvironment().getType(), deployment.getDeploymentMethod())) {
      throw new SecurityException("Insufficient permissions to cancel this deployment");
    }

    switch (deployment.getStatus()) {
      case QUEUED, WAITING -> {
        resolveOpenApprovals(deployment);
        deployment.setStatus(HeliosDeployment.Status.CANCELLED);
        heliosDeploymentRepository.save(deployment);
      }
      case IN_PROGRESS -> {
        deployment.setCancelRequested(true);
        heliosDeploymentRepository.save(deployment);
      }
      default ->
          throw new ResponseStatusException(
              HttpStatus.CONFLICT, "The deployment has already finished");
    }
  }

  // Same treatment as approvals that can no longer be acted on elsewhere: archive as EXPIRED.
  private void resolveOpenApprovals(HeliosDeployment deployment) {
    OffsetDateTime now = OffsetDateTime.now();
    for (DeploymentApprovalRequest row :
        approvalRequestRepository.findByHeliosDeployment(deployment)) {
      if (row.getState() == DeploymentApprovalRequest.State.PENDING
          || row.getState() == DeploymentApprovalRequest.State.FAILED_AT_GITHUB) {
        row.setState(DeploymentApprovalRequest.State.EXPIRED);
        row.setRespondedAt(now);
        row.setFailureReason("The deployment was cancelled.");
        approvalRequestRepository.save(row);
      }
    }
  }

  private boolean belongsToCurrentRepository(HeliosDeployment deployment) {
    Long repositoryId = RepositoryContext.getRepositoryId();
    return repositoryId != null
        && deployment.getEnvironment() != null
        && deployment.getEnvironment().getRepository() != null
        && repositoryId.equals(deployment.getEnvironment().getRepository().getRepositoryId());
  }

  /** Returns the stored playbook log of an agent deployment of the current repository. */
  public DeploymentLogResponse getAgentDeploymentLog(Long heliosDeploymentId) {
    heliosDeploymentRepository
        .findById(heliosDeploymentId)
        .filter(this::belongsToCurrentRepository)
        .filter(HeliosDeployment::isAgentDeployment)
        .orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Deployment not found"));
    List<DeploymentLogChunk> chunks =
        logChunkRepository.findByDeploymentIdOrderBySeq(heliosDeploymentId);
    boolean truncated =
        chunks.stream().anyMatch(c -> AgentJobService.TRUNCATION_MARKER.equals(c.getText()));
    return new DeploymentLogResponse(
        chunks.stream().map(DeploymentLogChunk::getText).toList(), truncated);
  }

  private boolean isCompletedWorkflowRunCancellationError(IOException exception) {
    String message = exception.getMessage();
    if (message == null) {
      return false;
    }

    String normalizedMessage = message.toLowerCase(Locale.ROOT);
    return normalizedMessage.contains(COMPLETED_WORKFLOW_RUN_CANCELLATION_MESSAGE);
  }

  private boolean syncTerminalWorkflowRunStateAfterFailedCancellation(Long workflowRunId) {
    Long repositoryId = RepositoryContext.getRepositoryId();
    return gitRepoRepository
        .findById(repositoryId)
        .map(GitRepository::getNameWithOwner)
        .map(repositoryNameWithOwner -> {
          try {
            return heliosDeploymentWorkflowRunSyncService.synchronizeTerminalStateFromWorkflowRun(
                repositoryNameWithOwner, workflowRunId);
          } catch (IOException syncException) {
            log.warn(
                "Failed to synchronize deployment state for workflow run {} after cancellation"
                    + " failed: {}",
                workflowRunId,
                syncException.getMessage());
            return false;
          }
        })
        .orElse(false);
  }

  /**
   * Retrieves detailed job status information for a GitHub workflow run.
   *
   * @param workflowRunId Workflow run ID to get job status for
   * @return List of workflow jobs with their steps
   * @throws DeploymentException if there's an error fetching the workflow job status
   */
  public WorkflowJobsResponse getWorkflowJobStatus(Long workflowRunId) {
    try {
      String repoNameWithOwner = resolveWorkflowRunRepositoryName(workflowRunId);

      // Call GitHub service to get raw JSON response
      final String rawJsonResponse =
          gitHubService.getWorkflowJobStatus(repoNameWithOwner, workflowRunId);

      // Parse JSON response to GitHub API structure
      ObjectMapper objectMapper = new ObjectMapper();
      objectMapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
      objectMapper.registerModule(new JavaTimeModule());
      objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

      try {
        return objectMapper.readValue(rawJsonResponse, WorkflowJobsResponse.class);
      } catch (Exception e) {
        log.error("Failed to parse GitHub API response: {}", e.getMessage());
        throw new DeploymentException("Failed to parse GitHub API response: " + e.getMessage(), e);
      }
    } catch (IOException e) {
      log.error("Failed to fetch workflow job status: {}", e.getMessage());
      throw new DeploymentException("Failed to fetch workflow job status: " + e.getMessage(), e);
    } catch (NoSuchElementException e) {
      log.error("Repository not found: {}", e.getMessage());
      throw new DeploymentException("Repository not found: " + e.getMessage(), e);
    }
  }

  private String resolveWorkflowRunRepositoryName(Long workflowRunId) {
    // Resolve strictly within the current repository so a foreign run id can never resolve another
    // repository's name (which would proxy that repo's GitHub job status back to the caller).
    final Long repositoryId = RepositoryContext.getRepositoryId();
    if (repositoryId == null) {
      throw new DeploymentException(
          "No repository context to resolve workflow run " + workflowRunId);
    }
    return workflowRunRepository
        .findByIdAndRepositoryRepositoryId(workflowRunId, repositoryId)
        .map(workflowRun -> workflowRun.getRepository().getNameWithOwner())
        .or(
            () ->
                heliosDeploymentRepository
                    .findByWorkflowRunId(workflowRunId)
                    .filter(
                        heliosDeployment ->
                            repositoryId.equals(
                                heliosDeployment
                                    .getEnvironment()
                                    .getRepository()
                                    .getRepositoryId()))
                    .map(
                        heliosDeployment ->
                            heliosDeployment.getEnvironment().getRepository().getNameWithOwner()))
        .or(
            () ->
                gitRepoRepository
                    .findById(repositoryId)
                    .map(GitRepository::getNameWithOwner))
        .orElseThrow(
            () ->
                new NoSuchElementException(
                    "Repository not found for workflow run " + workflowRunId));
  }
}
