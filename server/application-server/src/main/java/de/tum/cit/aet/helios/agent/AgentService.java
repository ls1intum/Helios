package de.tum.cit.aet.helios.agent;

import de.tum.cit.aet.helios.agent.dto.AgentDto;
import de.tum.cit.aet.helios.agent.dto.CreateAgentResponse;
import de.tum.cit.aet.helios.agent.dto.RegisterResult;
import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.filters.RepositoryContext;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class AgentService {

  /** lastSeenAt is written at most this often. */
  static final Duration LAST_SEEN_WRITE_INTERVAL = Duration.ofSeconds(30);

  /** An agent that has not been in contact for this long is shown as offline. */
  static final Duration ONLINE_WINDOW = Duration.ofSeconds(90);

  private final AgentRepository agentRepository;
  private final EnvironmentRepository environmentRepository;
  private final AgentTokenService tokenService;

  @Transactional
  public CreateAgentResponse create(String name, Set<Long> environmentIds) {
    if (agentRepository.existsByName(name)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "An agent with this name exists.");
    }
    Set<Environment> environments = resolveEnvironments(environmentIds, null);

    String enrollmentToken = tokenService.newEnrollmentToken();
    Agent agent = new Agent();
    agent.setName(name);
    agent.setEnrollmentTokenHash(tokenService.hash(enrollmentToken));
    agent.setEnvironments(environments);
    agent = agentRepository.save(agent);
    return new CreateAgentResponse(agent.getId(), agent.getName(), enrollmentToken);
  }

  /**
   * Exchanges a single-use enrollment token for the agent's own token. Empty if the token is
   * unknown, already used, or the agent is disabled.
   */
  @Transactional
  public Optional<RegisterResult> register(String enrollmentToken) {
    if (enrollmentToken == null || !enrollmentToken.startsWith("enr-")) {
      return Optional.empty();
    }
    String enrollmentHash = tokenService.hash(enrollmentToken);
    Optional<Agent> found = agentRepository.findByEnrollmentTokenHash(enrollmentHash);
    if (found.isEmpty()
        || !tokenService.matches(enrollmentToken, found.get().getEnrollmentTokenHash())) {
      return Optional.empty();
    }
    Agent agent = found.get();
    String agentToken = tokenService.newAgentToken(agent.getId());
    int consumed =
        agentRepository.consumeEnrollmentToken(
            agent.getId(), enrollmentHash, tokenService.hash(agentToken));
    if (consumed != 1) {
      return Optional.empty();
    }
    return Optional.of(new RegisterResult(agentToken, agent.getName()));
  }

  @Transactional
  public void setEnabled(Long id, boolean enabled) {
    Agent agent = find(id);
    agent.setEnabled(enabled);
    agentRepository.save(agent);
  }

  @Transactional
  public void assignEnvironments(Long id, Set<Long> environmentIds) {
    Agent agent = find(id);
    agent.setEnvironments(resolveEnvironments(environmentIds, id));
    agentRepository.saveAndFlush(agent);
  }

  /**
   * Lists all agents. Environment ids are limited to the current repository, so one repository's
   * admin does not learn about another repository's environments.
   */
  @Transactional(readOnly = true)
  public List<AgentDto> list() {
    Long repositoryId = RepositoryContext.getRepositoryId();
    OffsetDateTime now = OffsetDateTime.now();
    return agentRepository.findAll().stream()
        .map(
            a ->
                new AgentDto(
                    a.getId(),
                    a.getName(),
                    a.isEnabled(),
                    a.getLastSeenAt(),
                    a.getLastSeenAt() != null
                        && a.getLastSeenAt().isAfter(now.minus(ONLINE_WINDOW)),
                    a.getEnvironments().stream()
                        .filter(
                            e ->
                                repositoryId != null
                                    && repositoryId.equals(e.getRepository().getRepositoryId()))
                        .map(Environment::getId)
                        .collect(Collectors.toSet())))
        .toList();
  }

  /** Records contact, writing at most once per {@link #LAST_SEEN_WRITE_INTERVAL}. */
  @Transactional
  public void touch(Long agentId) {
    OffsetDateTime now = OffsetDateTime.now();
    agentRepository.touchLastSeen(agentId, now, now.minus(LAST_SEEN_WRITE_INTERVAL));
  }

  private Agent find(Long id) {
    return agentRepository
        .findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent not found."));
  }

  /**
   * Loads the environments, which must all belong to the current repository (400) and not be
   * served by an agent other than {@code agentId} (409).
   */
  private Set<Environment> resolveEnvironments(Set<Long> environmentIds, Long agentId) {
    Set<Environment> result = new HashSet<>();
    if (environmentIds == null || environmentIds.isEmpty()) {
      return result;
    }
    Long repositoryId = RepositoryContext.getRepositoryId();
    if (repositoryId == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Repository id is required.");
    }
    for (Long environmentId : environmentIds) {
      Environment environment =
          environmentRepository
              .findByIdAndRepositoryRepositoryId(environmentId, repositoryId)
              .orElseThrow(
                  () ->
                      new ResponseStatusException(
                          HttpStatus.BAD_REQUEST,
                          "Environment " + environmentId + " is not in this repository."));
      boolean servedByOther =
          agentRepository.findByEnvironmentId(environmentId).stream()
              .anyMatch(a -> !a.getId().equals(agentId));
      if (servedByOther) {
        throw new ResponseStatusException(
            HttpStatus.CONFLICT,
            "Environment " + environmentId + " is already served by another agent.");
      }
      result.add(environment);
    }
    return result;
  }
}
