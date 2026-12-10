package de.tum.cit.aet.helios.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@ExtendWith(MockitoExtension.class)
class AgentServiceTest {

  @Mock private AgentRepository agentRepository;
  @Mock private EnvironmentRepository environmentRepository;
  @Mock private AgentTokenService tokenService;
  @InjectMocks private AgentService agentService;

  @Test
  void create_uniqueConstraintViolation_isConflict() {
    when(agentRepository.existsByName("a")).thenReturn(false);
    when(tokenService.newEnrollmentToken()).thenReturn("enr-x");
    when(tokenService.hash("enr-x")).thenReturn("h");
    when(agentRepository.saveAndFlush(any(Agent.class)))
        .thenThrow(new DataIntegrityViolationException("duplicate"));

    assertThatThrownBy(() -> agentService.create("a", Set.of()))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void assignEnvironments_uniqueConstraintViolation_isConflict() {
    when(agentRepository.findById(1L)).thenReturn(Optional.of(new Agent()));
    when(agentRepository.saveAndFlush(any(Agent.class)))
        .thenThrow(new DataIntegrityViolationException("duplicate"));

    assertThatThrownBy(() -> agentService.assignEnvironments(1L, Set.of()))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void setEnabled_false_clearsTokenHash_andReEnableDoesNotRestoreIt() {
    Agent agent = new Agent();
    agent.setTokenHash("old-hash");
    when(agentRepository.findById(1L)).thenReturn(Optional.of(agent));

    agentService.setEnabled(1L, false);
    assertThat(agent.isEnabled()).isFalse();
    assertThat(agent.getTokenHash()).isNull();

    agentService.setEnabled(1L, true);
    assertThat(agent.isEnabled()).isTrue();
    assertThat(agent.getTokenHash()).isNull();
  }
}
