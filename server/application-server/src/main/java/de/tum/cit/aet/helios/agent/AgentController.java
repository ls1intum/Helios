package de.tum.cit.aet.helios.agent;

import de.tum.cit.aet.helios.agent.dto.CancelFlagResponse;
import de.tum.cit.aet.helios.agent.dto.JobDto;
import de.tum.cit.aet.helios.agent.dto.JobLogRequest;
import de.tum.cit.aet.helios.agent.dto.JobStatusRequest;
import de.tum.cit.aet.helios.agent.dto.RegisterRequest;
import de.tum.cit.aet.helios.agent.dto.RegisterResult;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Endpoints called by Helios Runner agents. Authentication is done by the agent chain. */
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentController {

  private final AgentService agentService;
  private final AgentJobService jobService;

  @PostMapping("/register")
  public ResponseEntity<RegisterResult> register(@RequestBody RegisterRequest request) {
    return agentService
        .register(request.enrollmentToken())
        .map(ResponseEntity::ok)
        .orElseGet(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
  }

  /** Claims the next job of the agent's environments: 200 with the job, or 204. */
  @PostMapping("/poll")
  public ResponseEntity<JobDto> poll(
      @RequestAttribute(AgentAuthFilter.AGENT_ATTRIBUTE) Agent agent) {
    return jobService
        .claimNext(agent)
        .map(ResponseEntity::ok)
        .orElseGet(() -> ResponseEntity.noContent().build());
  }

  @PostMapping("/jobs/{id}/status")
  public ResponseEntity<CancelFlagResponse> status(
      @RequestAttribute(AgentAuthFilter.AGENT_ATTRIBUTE) Agent agent,
      @PathVariable Long id,
      @RequestBody JobStatusRequest request) {
    return ResponseEntity.ok(jobService.reportStatus(agent, id, request.status()));
  }

  @PostMapping("/jobs/{id}/log")
  public ResponseEntity<CancelFlagResponse> log(
      @RequestAttribute(AgentAuthFilter.AGENT_ATTRIBUTE) Agent agent,
      @PathVariable Long id,
      @RequestBody JobLogRequest request) {
    return ResponseEntity.ok(jobService.appendLog(agent, id, request.lines(), request.phase()));
  }
}
