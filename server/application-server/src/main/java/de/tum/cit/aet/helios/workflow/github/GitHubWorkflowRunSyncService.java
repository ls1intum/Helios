package de.tum.cit.aet.helios.workflow.github;

import de.tum.cit.aet.helios.github.GitHubClientManager;
import de.tum.cit.aet.helios.github.GitHubFacade;
import de.tum.cit.aet.helios.gitrepo.GitRepoRepository;
import de.tum.cit.aet.helios.pullrequest.PullRequest;
import de.tum.cit.aet.helios.pullrequest.PullRequestRepository;
import de.tum.cit.aet.helios.util.DateUtil;
import de.tum.cit.aet.helios.workflow.GitHubWorkflowContext;
import de.tum.cit.aet.helios.workflow.WorkflowRepository;
import de.tum.cit.aet.helios.workflow.WorkflowRun;
import de.tum.cit.aet.helios.workflow.WorkflowRunRepository;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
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
   * Creates or updates the workflow run.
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
}
