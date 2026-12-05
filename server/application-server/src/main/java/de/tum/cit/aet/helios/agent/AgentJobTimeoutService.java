package de.tum.cit.aet.helios.agent;

import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeploymentRepository;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Fails jobs whose agent stopped contacting Helios, so the environment is free again. */
@Log4j2
@Service
@RequiredArgsConstructor
public class AgentJobTimeoutService {

  private final HeliosDeploymentRepository deploymentRepository;
  private final AgentJobService agentJobService;

  /** An agent silent for this long is assumed dead. */
  @Value("${helios.agent.silent-after:PT10M}")
  private Duration silentAfter;

  @Scheduled(cron = "${helios.agent.job-timeout-check.cron:0 * * * * *}")
  @Transactional
  public void failSilentAgentJobs() {
    OffsetDateTime threshold = OffsetDateTime.now().minus(silentAfter);
    List<HeliosDeployment> candidates =
        deploymentRepository.findInProgressOfSilentAgents(threshold);
    for (HeliosDeployment candidate : candidates) {
      // Re-read under lock: the agent may have reported a status in the meantime.
      deploymentRepository
          .findByIdForUpdate(candidate.getId())
          .filter(d -> d.getStatus() == HeliosDeployment.Status.IN_PROGRESS)
          .ifPresent(
              d -> {
                log.warn("Agent went silent, failing deployment {}", d.getId());
                d.setStatus(HeliosDeployment.Status.FAILED);
                agentJobService.appendSystemLine(d, "agent went silent");
              });
    }
  }
}
