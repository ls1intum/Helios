package de.tum.cit.aet.helios.agent;

import de.tum.cit.aet.helios.agent.dto.AgentDto;
import de.tum.cit.aet.helios.agent.dto.AssignEnvironmentsRequest;
import de.tum.cit.aet.helios.agent.dto.CreateAgentRequest;
import de.tum.cit.aet.helios.agent.dto.CreateAgentResponse;
import de.tum.cit.aet.helios.agent.dto.SetEnabledRequest;
import de.tum.cit.aet.helios.config.security.annotations.EnforceAdmin;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Repository-admin API to manage Helios Runner agents. */
@RestController
@RequestMapping("/api/agents")
@RequiredArgsConstructor
public class AgentAdminController {

  private final AgentService agentService;

  @PostMapping
  @EnforceAdmin
  public ResponseEntity<CreateAgentResponse> create(
      @Valid @RequestBody CreateAgentRequest request) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(agentService.create(request.name(), request.environmentIds()));
  }

  @GetMapping
  @EnforceAdmin
  public ResponseEntity<List<AgentDto>> list() {
    return ResponseEntity.ok(agentService.list());
  }

  @PutMapping("/{id}/enabled")
  @EnforceAdmin
  public ResponseEntity<Void> setEnabled(
      @PathVariable Long id, @RequestBody SetEnabledRequest request) {
    agentService.setEnabled(id, request.enabled());
    return ResponseEntity.ok().build();
  }

  @PutMapping("/{id}/environments")
  @EnforceAdmin
  public ResponseEntity<Void> assignEnvironments(
      @PathVariable Long id, @RequestBody AssignEnvironmentsRequest request) {
    agentService.assignEnvironments(id, request.environmentIds());
    return ResponseEntity.ok().build();
  }
}
