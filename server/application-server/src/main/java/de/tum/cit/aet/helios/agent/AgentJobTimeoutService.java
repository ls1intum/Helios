package de.tum.cit.aet.helios.agent;

import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeploymentRepository;
import de.tum.cit.aet.helios.notification.DeploymentNotificationService;
import java.time.Duration;
import java.time.OffsetDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Fails jobs whose agent stopped contacting Helios, so the environment is free again. */
@Log4j2
@Service
@RequiredArgsConstructor
public class AgentJobTimeoutService {

  private final HeliosDeploymentRepository deploymentRepository;
  private final AgentJobService agentJobService;
  private final TransactionTemplate transactionTemplate;
  private final DeploymentNotificationService deploymentNotificationService;

  /** An agent silent for this long is assumed dead. */
  @Value("${helios.agent.silent-after:PT10M}")
  private Duration silentAfter;

  @Scheduled(cron = "${helios.agent.job-timeout-check.cron:0 * * * * *}")
  public void failSilentAgentJobs() {
    OffsetDateTime threshold = OffsetDateTime.now().minus(silentAfter);
    for (Long id : deploymentRepository.findIdsInProgressOfSilentAgents(threshold)) {
      try {
        failIfStillSilent(id, threshold);
      } catch (RuntimeException e) {
        log.error("Could not fail silent agent deployment {}", id, e);
      }
    }
  }

  /**
   * Fails one deployment in its own transaction, but only if, under the row lock, it is still
   * running and its agent still silent (a status report or heartbeat may have committed since the
   * candidate was read).
   */
  void failIfStillSilent(Long id, OffsetDateTime threshold) {
    transactionTemplate.executeWithoutResult(
        tx ->
            deploymentRepository
                .findSilentInProgressForUpdate(id, threshold)
                .ifPresent(
                    d -> {
                      log.warn("Agent went silent, failing deployment {}", d.getId());
                      d.setStatus(HeliosDeployment.Status.FAILED);
                      agentJobService.appendSystemLine(d.getId(), "agent went silent");
                      deploymentNotificationService.notifyDeploymentFailed(d);
                    }));
  }
}
