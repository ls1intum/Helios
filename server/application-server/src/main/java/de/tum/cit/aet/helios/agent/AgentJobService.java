package de.tum.cit.aet.helios.agent;

import de.tum.cit.aet.helios.agent.dto.CancelFlagResponse;
import de.tum.cit.aet.helios.agent.dto.JobDto;
import de.tum.cit.aet.helios.agent.dto.JobLogRequest;
import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.environment.EnvironmentService;
import de.tum.cit.aet.helios.heliosdeployment.DeploymentLogChunk;
import de.tum.cit.aet.helios.heliosdeployment.DeploymentLogChunkRepository;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeploymentRepository;
import de.tum.cit.aet.helios.notification.DeploymentNotificationService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** The job protocol of Helios Runner agents: claim, log, status. */
@Service
@RequiredArgsConstructor
public class AgentJobService {

  /** Largest accepted log request (UTF-8 bytes of the joined lines). */
  static final int MAX_REQUEST_BYTES = 64 * 1024;

  /** Largest stored log per deployment, in characters. */
  static final int MAX_STORED_CHARS = 5 * 1024 * 1024;

  public static final String TRUNCATION_MARKER = "[log truncated: size limit reached]";

  /** Stored in place of a NUL character (U+FFFD REPLACEMENT CHARACTER). */
  static final char NUL_REPLACEMENT = 0xFFFD;

  /** Log line written when a polling agent still holds a running job. */
  public static final String ABANDONED_LINE = "agent restarted; job abandoned";

  private static final Set<HeliosDeployment.Status> TERMINAL_STATUSES =
      Set.of(
          HeliosDeployment.Status.DEPLOYMENT_SUCCESS,
          HeliosDeployment.Status.FAILED,
          HeliosDeployment.Status.CANCELLED);

  private final HeliosDeploymentRepository deploymentRepository;
  private final DeploymentLogChunkRepository logChunkRepository;
  private final AgentRepository agentRepository;
  private final EnvironmentService environmentService;
  private final EnvironmentRepository environmentRepository;
  private final DeploymentNotificationService deploymentNotificationService;

  /**
   * Hands the oldest queued job of the agent's environments to the agent. Exclusive: the row is
   * locked with SKIP LOCKED, so concurrent callers never get the same job.
   *
   * <p>An agent runs one job at a time and never polls while it runs one, so a job it still holds
   * as running was abandoned (the agent crashed or restarted mid-job): it is failed first, which
   * frees the environment instead of blocking it until the silence timeout, which a restarted
   * agent never reaches.
   */
  @Transactional
  public Optional<JobDto> claimNext(Agent agent) {
    failAbandonedJobs(agent);
    // The agent attribute is detached and its environments are lazy: query the ids.
    List<Long> environmentIds = agentRepository.findEnvironmentIds(agent.getId());
    if (environmentIds.isEmpty()) {
      return Optional.empty();
    }
    return deploymentRepository
        .findNextQueuedForUpdate(environmentIds)
        .map(
            deployment -> {
              deployment.setStatus(HeliosDeployment.Status.IN_PROGRESS);
              deployment.setAgent(agentRepository.getReferenceById(agent.getId()));
              // The PRE-DEPLOYMENT step starts: the agent prepares the run.
              deployment.setWorkflowStartedAt(OffsetDateTime.now());
              return new JobDto(
                  deployment.getId(),
                  deployment.getEnvironment().getName(),
                  deployment.getSha(),
                  requesterOf(deployment),
                  deployment.getPlaybookRepository(),
                  deployment.getPlaybookBranch(),
                  deployment.getPlaybookPath());
            });
  }

  private void failAbandonedJobs(Agent agent) {
    for (HeliosDeployment abandoned :
        deploymentRepository.findInProgressOfAgentForUpdate(agent.getId())) {
      abandoned.setStatus(HeliosDeployment.Status.FAILED);
      appendSystemLine(abandoned.getId(), ABANDONED_LINE);
      deploymentNotificationService.notifyDeploymentFailed(abandoned);
    }
  }

  /**
   * The requester's GitHub login. {@code HeliosDeployment.user} holds the identity provider's
   * subject id, which is meaningless to an operator, so rows without a creator show "unknown".
   */
  private static String requesterOf(HeliosDeployment deployment) {
    return deployment.getCreator() != null && deployment.getCreator().getLogin() != null
        ? deployment.getCreator().getLogin()
        : "unknown";
  }

  /** Records the terminal status of a job owned by {@code agent}. */
  @Transactional
  public CancelFlagResponse reportStatus(
      Agent agent, Long jobId, HeliosDeployment.Status terminal) {
    if (terminal == null || !TERMINAL_STATUSES.contains(terminal)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Status must be DEPLOYMENT_SUCCESS, FAILED or CANCELLED.");
    }
    HeliosDeployment deployment = findOwned(agent, jobId);
    if (deployment.getStatus() != HeliosDeployment.Status.IN_PROGRESS) {
      if (deployment.getStatus() != terminal) {
        throw new ResponseStatusException(
            HttpStatus.CONFLICT,
            "The job already finished with status " + deployment.getStatus());
      }
      // Repeated report of a finished job: nothing may run for it any more.
      return new CancelFlagResponse(true);
    }
    deployment.setStatus(terminal);
    if (deployment.getDeployJobStartedAt() != null) {
      deployment.setDeployDurationSeconds(
          secondsBetween(deployment.getDeployJobStartedAt(), OffsetDateTime.now()));
    }
    if (terminal == HeliosDeployment.Status.DEPLOYMENT_SUCCESS) {
      // Targeted updates: the environment is versioned and must not fail on concurrent changes.
      Environment environment = deployment.getEnvironment();
      environmentRepository.updateDeployedAt(environment.getId(), OffsetDateTime.now());
      environmentService.markStatusAsChanged(environment);
    } else if (terminal == HeliosDeployment.Status.FAILED) {
      deploymentNotificationService.notifyDeploymentFailed(deployment);
    }
    return new CancelFlagResponse(deployment.isCancelRequested());
  }

  /**
   * Appends output of a job owned by {@code agent}; no lines is a heartbeat. The first request
   * with phase RUNNING starts the DEPLOYMENT step.
   */
  @Transactional
  public CancelFlagResponse appendLog(
      Agent agent, Long jobId, List<String> lines, JobLogRequest.Phase phase) {
    if (lines == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "lines is required.");
    }
    String text = String.join("\n", lines);
    if (text.getBytes(StandardCharsets.UTF_8).length > MAX_REQUEST_BYTES) {
      throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Log request too large.");
    }
    HeliosDeployment deployment = findOwned(agent, jobId);

    if (deployment.getStatus() != HeliosDeployment.Status.IN_PROGRESS) {
      // Finished job (for example failed by the silence timeout while the agent was cut off):
      // output is dropped, the call still succeeds so an agent re-sending buffered output does not
      // fail, and the agent is told to stop, since nothing may run for this job any more.
      return new CancelFlagResponse(true);
    }
    // Keeps the 20-minute staleness rule from marking a long, quiet job UNKNOWN.
    OffsetDateTime now = OffsetDateTime.now();
    if (phase == JobLogRequest.Phase.RUNNING && deployment.getDeployJobStartedAt() == null) {
      deployment.setDeployJobStartedAt(now);
      if (deployment.getWorkflowStartedAt() != null) {
        deployment.setPreDeployDurationSeconds(
            secondsBetween(deployment.getWorkflowStartedAt(), now));
      }
    }
    OffsetDateTime updated = deployment.getStatusUpdatedAt();
    if (updated == null || updated.isBefore(now.minus(AgentService.LAST_SEEN_WRITE_INTERVAL))) {
      deployment.setStatusUpdatedAt(now);
    }
    if (!lines.isEmpty()) {
      store(deployment, withoutNul(text));
    }
    return new CancelFlagResponse(deployment.isCancelRequested());
  }

  /** Appends a line written by Helios itself (not subject to the size cap). */
  @Transactional
  public void appendSystemLine(Long deploymentId, String line) {
    int next =
        logChunkRepository
            .findTopByDeploymentIdOrderBySeqDesc(deploymentId)
            .map(c -> c.getSeq() + 1)
            .orElse(0);
    saveChunk(deploymentRepository.getReferenceById(deploymentId), next, line);
  }

  private static int secondsBetween(OffsetDateTime start, OffsetDateTime end) {
    return (int) Math.max(0, Duration.between(start, end).toSeconds());
  }

  /** PostgreSQL text cannot hold NUL characters, so they are replaced before storing. */
  static String withoutNul(String text) {
    return text.indexOf('\0') < 0 ? text : text.replace('\0', NUL_REPLACEMENT);
  }

  private void store(HeliosDeployment deployment, String text) {
    if (logChunkRepository.existsByDeploymentIdAndText(deployment.getId(), TRUNCATION_MARKER)) {
      return; // already truncated: drop further output
    }
    Optional<DeploymentLogChunk> last =
        logChunkRepository.findTopByDeploymentIdOrderBySeqDesc(deployment.getId());
    int next = last.map(c -> c.getSeq() + 1).orElse(0);
    long stored = logChunkRepository.sumLengthByDeploymentId(deployment.getId());
    long remaining = MAX_STORED_CHARS - stored;
    if (text.length() <= remaining) {
      saveChunk(deployment, next, text);
      return;
    }
    if (remaining > 0) {
      saveChunk(deployment, next++, text.substring(0, (int) remaining));
    }
    saveChunk(deployment, next, TRUNCATION_MARKER);
  }

  private void saveChunk(HeliosDeployment deployment, int seq, String text) {
    DeploymentLogChunk chunk = new DeploymentLogChunk();
    chunk.setDeployment(deployment);
    chunk.setSeq(seq);
    chunk.setText(text);
    logChunkRepository.save(chunk);
  }

  /** The job, locked for update, if it belongs to the agent; otherwise 404. */
  private HeliosDeployment findOwned(Agent agent, Long jobId) {
    return deploymentRepository
        .findByIdForUpdate(jobId)
        .filter(d -> d.getAgent() != null && d.getAgent().getId().equals(agent.getId()))
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Job not found."));
  }
}
