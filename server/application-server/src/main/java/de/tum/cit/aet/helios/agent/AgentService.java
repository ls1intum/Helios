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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class AgentService {

  /** lastSeenAt is written at most this often. */
  static final Duration LAST_SEEN_WRITE_INTERVAL = Duration.ofSeconds(30);

  private final AgentRepository agentRepository;
  private final EnvironmentRepository environmentRepository;
  private final AgentTokenService tokenService;

  /** An agent that has not been in contact for this long is considered offline. */
  @Value("${helios.agent.offline-after:PT1M}")
  private Duration offlineAfter;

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
    try {
      agent = agentRepository.saveAndFlush(agent);
    } catch (DataIntegrityViolationException e) {
      // A concurrent request won the race for the name or an environment (UNIQUE constraints).
      throw conflict();
    }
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
    Agent agent = findManageable(id);
    agent.setEnabled(enabled);
    if (!enabled) {
      // Disabling revokes the token for good: a re-enabled agent cannot reuse it. Rotation is
      // disable + create a new agent.
      agent.setTokenHash(null);
    }
    agentRepository.save(agent);
  }

  @Transactional
  public void assignEnvironments(Long id, Set<Long> environmentIds) {
    Agent agent = findManageable(id);
    agent.setEnvironments(resolveEnvironments(environmentIds, id));
    try {
      agentRepository.saveAndFlush(agent);
    } catch (DataIntegrityViolationException e) {
      throw conflict();
    }
  }

  private static ResponseStatusException conflict() {
    return new ResponseStatusException(
        HttpStatus.CONFLICT, "The agent name or an environment is already in use.");
  }

  /**
   * Lists the agents of the current repository: those serving at least one of its environments and
   * those serving none. Environment ids are limited to the current repository.
   */
  @Transactional(readOnly = true)
  public List<AgentDto> list() {
    Long repositoryId = RepositoryContext.getRepositoryId();
    return agentRepository.findAll().stream()
        .filter(
            a ->
                a.getEnvironments().isEmpty()
                    || a.getEnvironments().stream().anyMatch(e -> inRepository(e, repositoryId)))
        .map(
            a ->
                new AgentDto(
                    a.getId(),
                    a.getName(),
                    a.isEnabled(),
                    a.getLastSeenAt(),
                    isOnline(a.getLastSeenAt()),
                    a.getEnvironments().stream()
                        .filter(e -> inRepository(e, repositoryId))
                        .map(Environment::getId)
                        .collect(Collectors.toSet())))
        .toList();
  }

  /** Whether contact at {@code lastSeenAt} is recent enough to count as online. */
  public boolean isOnline(OffsetDateTime lastSeenAt) {
    return lastSeenAt != null && lastSeenAt.isAfter(OffsetDateTime.now().minus(offlineAfter));
  }

  private static boolean inRepository(Environment environment, Long repositoryId) {
    return repositoryId != null
        && repositoryId.equals(environment.getRepository().getRepositoryId());
  }

  /** The agent, unless it serves an environment of another repository (403). */
  private Agent findManageable(Long id) {
    Agent agent = find(id);
    Long repositoryId = RepositoryContext.getRepositoryId();
    if (agent.getEnvironments().stream().anyMatch(e -> !inRepository(e, repositoryId))) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "The agent belongs to another repository.");
    }
    return agent;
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
