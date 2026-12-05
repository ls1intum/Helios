package de.tum.cit.aet.helios.workflow.github;

import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.github.GitHubClientManager;
import de.tum.cit.aet.helios.github.GitHubFacade;
import de.tum.cit.aet.helios.gitrepo.GitRepoRepository;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeploymentRepository;
import de.tum.cit.aet.helios.nats.NatsNotificationPublisherService;
import de.tum.cit.aet.helios.notification.email.DeploymentFailurePayload;
import de.tum.cit.aet.helios.pullrequest.PullRequest;
import de.tum.cit.aet.helios.pullrequest.PullRequestRepository;
import de.tum.cit.aet.helios.util.DateUtil;
import de.tum.cit.aet.helios.util.DeploymentFailureNotificationDecider;
import de.tum.cit.aet.helios.workflow.GitHubWorkflowContext;
import de.tum.cit.aet.helios.workflow.Workflow;
import de.tum.cit.aet.helios.workflow.WorkflowRepository;
import de.tum.cit.aet.helios.workflow.WorkflowRun;
import de.tum.cit.aet.helios.workflow.WorkflowRunRepository;
import de.tum.cit.aet.helios.workflow.WorkflowService;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.kohsuke.github.GHPullRequest;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHWorkflowRun;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Log4j2
@Service
@RequiredArgsConstructor
public class GitHubWorkflowRunSyncService {
  private final WorkflowRunRepository workflowRunRepository;
  private final GitHubWorkflowRunConverter workflowRunConverter;
  private final GitRepoRepository gitRepoRepository;
  private final PullRequestRepository pullRequestRepository;
  private final WorkflowRepository workflowRepository;
  private final WorkflowService workflowService;
  private final HeliosDeploymentRepository heliosDeploymentRepository;
  private final DeploymentFailureNotificationDecider deploymentFailureNotificationDecider;
  private final NatsNotificationPublisherService notificationPublisherService;
  private final GitHubFacade github;
  private final GitHubClientManager clientManager;
  private final TransactionTemplate transactionTemplate;

  /**
   * Serializes concurrent processing of the same run and retries a lost duplicate-key race. The
   * public entry points deliberately open their own transaction through the template (instead of
   * {@code @Transactional}) so that the commit happens inside the guard.
   */
  private final WorkflowRunProcessingGuard processingGuard = new WorkflowRunProcessingGuard();

  /**
   * Creates or updates the workflow run and its related deployment state.
   *
   * <p>Safe to call concurrently for the same run: the calls are serialized per run id.
   *
   * @param ghWorkflowRun the workflow run as reported by GitHub
   * @return the stored run, or {@code null} if the run is not tracked
   */
  public WorkflowRun processRun(GHWorkflowRun ghWorkflowRun) {
    return processInTransaction(ghWorkflowRun, null);
  }

  /**
   * Like {@link #processRun(GHWorkflowRun)}, additionally applying the workflow context artifact
   * (triggering run, head branch and sha).
   *
   * @param ghWorkflowRun the workflow run as reported by GitHub
   * @param context the context extracted from the run's artifact
   * @return the stored run, or {@code null} if the run is not tracked
   */
  public WorkflowRun processRunWithContext(
      GHWorkflowRun ghWorkflowRun, GitHubWorkflowContext context) {
    return processInTransaction(ghWorkflowRun, context);
  }

  private WorkflowRun processInTransaction(
      GHWorkflowRun ghWorkflowRun, GitHubWorkflowContext context) {
    return processingGuard.execute(
        ghWorkflowRun.getId(),
        () -> transactionTemplate.execute(status -> process(ghWorkflowRun, context)));
  }

  private WorkflowRun process(GHWorkflowRun ghWorkflowRun,
                              GitHubWorkflowContext context) {
    var result =
        workflowRunRepository
            .findById(ghWorkflowRun.getId())
            .map(
                workflowRun -> {
                  try {
                    if (workflowRun.getUpdatedAt() == null
                        || workflowRun
                        .getUpdatedAt()
                        .isBefore(
                            DateUtil.convertToOffsetDateTime(ghWorkflowRun.getUpdatedAt()))) {
                      return workflowRunConverter.update(ghWorkflowRun, workflowRun);
                    }
                    return workflowRun;
                  } catch (IOException e) {
                    log.error(
                        "Failed to update worfklow run {}: {}",
                        ghWorkflowRun.getId(),
                        e.getMessage());
                    return null;
                  }
                })
            .orElseGet(() -> workflowRunConverter.convert(ghWorkflowRun));

    if (result == null) {
      return null;
    }

    // Link with existing repository if not already linked
    if (result.getRepository() == null) {
      var nameWithOwner = ghWorkflowRun.getRepository().getFullName();
      var repository = gitRepoRepository.findByNameWithOwner(nameWithOwner);

      if (repository != null) {
        result.setRepository(repository);
      }
    }

    if (result.getWorkflow() == null) {
      var workflow = workflowRepository.findById(ghWorkflowRun.getWorkflowId());

      // We don't want to create runs for workflows that are not in our database
      if (workflow.isEmpty()) {
        log.warn(
            "Workflow {} not found in database, skipping workflow run {}",
            ghWorkflowRun.getWorkflowId(),
            ghWorkflowRun.getId());
        return null;
      }

      result.setWorkflow(workflow.get());
    }

    try {
      Set<PullRequest> pullRequests = new HashSet<>();

      loadPullRequests(ghWorkflowRun)
          .forEach(
              pullRequest -> {
                var pr = pullRequestRepository.findById(pullRequest.getId());

                if (!pr.isEmpty()) {
                  pullRequests.add(pr.get());
                }
              });

      result.setPullRequests(pullRequests);
    } catch (IOException e) {
      log.error(
          "Failed to process pull requests for workflow run {}: {}",
          ghWorkflowRun.getId(),
          e.getMessage());
    }

    // If we have a context, set triggeredWorkflowRunId, headBranch, headSha
    // And find matching open PR if available.
    if (context != null) {
      log.info("Applying GitHubWorkflowContext: runId={}, branch={}, sha={}",
          context.runId(), context.headBranch(), context.headSha());

      result.setTriggeredWorkflowRunId(context.runId());
      result.setHeadBranch(context.headBranch());
      result.setHeadSha(context.headSha());

      // Find a matching open PR
      if (result.getRepository() != null) {
        var repositoryId = result.getRepository().getRepositoryId();
        pullRequestRepository
            .findOpenPrByBranchNameOrSha(repositoryId, context.headBranch(), context.headSha())
            .ifPresent(pr -> result.setPullRequests(new HashSet<>(Collections.singletonList(pr))

            ));
      }
    }


    // Process the workflow run for HeliosDeployment
    try {
      processRunForHeliosDeployment(ghWorkflowRun);
    } catch (IOException e) {
      log.error(
          "Failed to process workflow run {} for HeliosDeployment: {}",
          ghWorkflowRun.getId(),
          e.getMessage());
    }

    workflowRunRepository.save(result);

    return result;
  }

  private List<GHPullRequest> loadPullRequests(GHWorkflowRun ghWorkflowRun) throws IOException {
    try {
      return ghWorkflowRun.getPullRequests();
    } catch (IOException e) {
      if (!isBadCredentials(e)) {
        throw e;
      }

      log.warn(
          "Bad credentials while loading pull requests for workflow run {}. "
              + "Refreshing client and retrying once.",
          ghWorkflowRun.getId());

      clientManager.forceRefreshClient();

      GHRepository freshRepository =
          github.getRepository(ghWorkflowRun.getRepository().getFullName());
      GHWorkflowRun freshRun = freshRepository.getWorkflowRun(ghWorkflowRun.getId());
      return freshRun.getPullRequests();
    }
  }

  private boolean isBadCredentials(IOException e) {
    String message = e.getMessage();
    return message != null
        && (message.contains("Bad credentials") || message.contains("\"status\": \"401\""));
  }

  private void processRunForHeliosDeployment(GHWorkflowRun workflowRun) throws IOException {
    // Get the deployment workflow set by the managers
    List<Workflow> deploymentWorkflows =
        workflowService.getDeploymentWorkflowsForAllEnv(workflowRun.getRepository().getId());
    if (deploymentWorkflows.isEmpty()) {
      log.debug(
          "No deployment workflow found while processing workflow run {}", workflowRun.getId());
      return;
    }

    boolean isDeploymentWorkflowRun =
        deploymentWorkflows.stream()
            .anyMatch(workflow -> workflow.getId().equals(workflowRun.getWorkflowId()));

    if (!isDeploymentWorkflowRun) {
      log.debug("Workflow run {} is not a deployment workflow run", workflowRun.getId());

      return;
    }

    // TODO: We need to check whether workflow run is triggered via Helios-App or via the Github UI
    // Library that we are using didin't implement this feature. We need to get the user who
    // triggered the workflow run
    // Then we can check whether it's triggered via Helios-App or a Github User via Github UI.
    // We only need to update heliosDeployment if it's triggered via Helios-App

    // First try exact match by workflowRunId (set during dispatch if GitHub returned run details).
    // Fall back to branch name + time heuristic only when the ID is not yet known, but skip
    // any HeliosDeployment that already has a different workflowRunId — that means it belongs
    // to a different run and we must not overwrite it.
    Optional<HeliosDeployment> heliosDeploymentOpt =
        heliosDeploymentRepository.findByWorkflowRunId(workflowRun.getId());

    if (heliosDeploymentOpt.isEmpty()) {
      heliosDeploymentOpt =
          heliosDeploymentRepository
              // Agent deployments never have a workflow run and must not be adopted by one.
              .findTopByBranchNameAndDeploymentMethodAndCreatedAtLessThanEqualOrderByCreatedAtDesc(
                  workflowRun.getHeadBranch(),
                  Environment.DeploymentMethod.GITHUB,
                  DateUtil.convertToOffsetDateTime(workflowRun.getRunStartedAt()))
              .filter(
                  hd ->
                      hd.getWorkflowRunId() == null
                          || hd.getWorkflowRunId().equals(workflowRun.getId()));
    }

    heliosDeploymentOpt.ifPresent(
            heliosDeployment -> {
              try {
                if (workflowRun
                    .getUpdatedAt()
                    .toInstant()
                    .isAfter(heliosDeployment.getUpdatedAt().toInstant())
                    || workflowRun
                    .getUpdatedAt()
                    .toInstant()
                    .equals(heliosDeployment.getUpdatedAt().toInstant())) {
                  heliosDeployment.setUpdatedAt(
                      DateUtil.convertToOffsetDateTime(workflowRun.getUpdatedAt()));
                  HeliosDeployment.Status mappedStatus =
                      mapLiveWorkflowRunStatus(
                          workflowRun.getStatus(), workflowRun.getConclusion());
                  log.debug("Mapped status {} to {}", workflowRun.getStatus(), mappedStatus);

                  try {
                    if (mappedStatus == HeliosDeployment.Status.FAILED
                        && heliosDeployment.getStatus() != HeliosDeployment.Status.FAILED
                        && deploymentFailureNotificationDecider.shouldNotify(workflowRun,
                        heliosDeployment.getCreator())) {
                      log.info("Sending failure notification in WorkflowRunSyncService to {}",
                          heliosDeployment.getCreator().getNotificationEmail());

                      final String prNumber = Optional.ofNullable(heliosDeployment.getPullRequest())
                          .map(PullRequest::getNumber)
                          .map(String::valueOf)
                          .orElse("");

                      notificationPublisherService.send(
                          heliosDeployment.getCreator(),
                          new DeploymentFailurePayload(
                              heliosDeployment.getCreator().getLogin(),
                              heliosDeployment.getBranchName(),
                              prNumber,
                              heliosDeployment.getEnvironment().getName(),
                              workflowRun.getHtmlUrl().toString(),
                              heliosDeployment.getEnvironment().getRepository().getRepositoryId()
                                  .toString(),
                              heliosDeployment.getEnvironment().getRepository().getNameWithOwner()
                          )
                      );
                    }
                  } catch (Exception e) {
                    log.warn(
                        "Failed to send deployment failure notification for workflow run {}: {}",
                        workflowRun.getId(),
                        e.getMessage());
                  }

                  // Update the deployment status
                  heliosDeployment.setStatus(mappedStatus);

                  if (heliosDeployment.getWorkflowStartedAt() == null
                      && workflowRun.getRunStartedAt() != null) {
                    heliosDeployment.setWorkflowStartedAt(
                        DateUtil.convertToOffsetDateTime(workflowRun.getRunStartedAt()));
                  }

                  // Update the workflow run html url, so we can show the approval url
                  // to the user before the Github deployment is created
                  heliosDeployment.setWorkflowRunId(workflowRun.getId());
                  heliosDeployment.setWorkflowRunHtmlUrl(workflowRun.getHtmlUrl().toString());

                  log.info(
                      "Updated HeliosDeployment {} to status {}",
                      heliosDeployment.getId(),
                      mappedStatus);
                  heliosDeploymentRepository.save(heliosDeployment);
                }
              } catch (IOException e) {
                e.printStackTrace();
              }
            });
  }

  static HeliosDeployment.Status mapLiveWorkflowRunStatus(
      GHWorkflowRun.Status workflowStatus, GHWorkflowRun.Conclusion workflowConclusion) {
    if (workflowStatus == GHWorkflowRun.Status.PENDING) {
      return HeliosDeployment.Status.WAITING;
    } else if (workflowStatus == GHWorkflowRun.Status.QUEUED) {
      return HeliosDeployment.Status.QUEUED;
    } else if (workflowStatus == GHWorkflowRun.Status.IN_PROGRESS) {
      return HeliosDeployment.Status.IN_PROGRESS;
    } else if (workflowStatus == GHWorkflowRun.Status.COMPLETED) {
      return switch (workflowConclusion) {
        case SUCCESS -> HeliosDeployment.Status.DEPLOYMENT_SUCCESS;
        case CANCELLED -> HeliosDeployment.Status.CANCELLED;
        case FAILURE, STARTUP_FAILURE, TIMED_OUT -> HeliosDeployment.Status.FAILED;
        default -> HeliosDeployment.Status.UNKNOWN;
      };
    } else {
      return HeliosDeployment.Status.UNKNOWN;
    }
  }
}
