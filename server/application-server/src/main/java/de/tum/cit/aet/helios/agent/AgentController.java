package de.tum.cit.aet.helios.agent;

import de.tum.cit.aet.helios.agent.dto.RegisterRequest;
import de.tum.cit.aet.helios.agent.dto.RegisterResult;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Endpoints called by Helios Runner agents. Authentication is done by the agent chain. */
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentController {

  private final AgentService agentService;

  @PostMapping("/register")
  public ResponseEntity<RegisterResult> register(@RequestBody RegisterRequest request) {
    return agentService
        .register(request.enrollmentToken())
        .map(ResponseEntity::ok)
        .orElseGet(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
  }

  /** Stub until the job endpoints exist: there is never a job. */
  @PostMapping("/poll")
  public ResponseEntity<Void> poll() {
    return ResponseEntity.noContent().build();
  }
}
