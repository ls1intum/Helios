package de.tum.cit.aet.helios.agent;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AgentRepository extends JpaRepository<Agent, Long> {

  boolean existsByName(String name);

  Optional<Agent> findByEnrollmentTokenHash(String enrollmentTokenHash);

  /** Agents that currently serve the given environment (at most one, by the schema). */
  @Query("SELECT a FROM Agent a JOIN a.environments e WHERE e.id = :environmentId")
  List<Agent> findByEnvironmentId(@Param("environmentId") Long environmentId);

  /** Whether an enabled agent serves at least one environment of the repository. */
  @Query(
      "SELECT COUNT(a) > 0 FROM Agent a JOIN a.environments e "
          + "WHERE a.enabled = true AND e.repository.repositoryId = :repositoryId")
  boolean existsEnabledInRepository(@Param("repositoryId") Long repositoryId);

  /** Ids of the environments served by the agent. */
  @Query("SELECT e.id FROM Agent a JOIN a.environments e WHERE a.id = :agentId")
  List<Long> findEnvironmentIds(@Param("agentId") Long agentId);

  /**
   * Atomically consumes the enrollment token: succeeds (returns 1) for exactly one caller even
   * under concurrent registration.
   */
  @Modifying
  @Query(
      "UPDATE Agent a SET a.enrollmentTokenHash = NULL, a.tokenHash = :tokenHash "
          + "WHERE a.id = :id AND a.enrollmentTokenHash = :enrollmentTokenHash "
          + "AND a.enabled = true")
  int consumeEnrollmentToken(
      @Param("id") Long id,
      @Param("enrollmentTokenHash") String enrollmentTokenHash,
      @Param("tokenHash") String tokenHash);

  /** Writes lastSeenAt only if the stored value is missing or older than {@code threshold}. */
  @Modifying
  @Query(
      "UPDATE Agent a SET a.lastSeenAt = :now "
          + "WHERE a.id = :id AND (a.lastSeenAt IS NULL OR a.lastSeenAt < :threshold)")
  int touchLastSeen(
      @Param("id") Long id,
      @Param("now") OffsetDateTime now,
      @Param("threshold") OffsetDateTime threshold);
}
