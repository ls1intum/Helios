package de.tum.cit.aet.helios.environment;

import de.tum.cit.aet.helios.gitrepo.GitRepository;
import de.tum.cit.aet.helios.gitreposettings.GitRepoSettings;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface EnvironmentRepository extends JpaRepository<Environment, Long> {

  /**
   * Updates only the status-changed timestamp. This deliberately bypasses the {@code @Version}
   * check: callers hold a possibly stale entity, and a concurrent update of an unrelated column
   * (lock, status check, workflow sync) must not make this write fail.
   */
  @Modifying
  @Query("UPDATE Environment e SET e.statusChangedAt = :statusChangedAt WHERE e.id = :id")
  int updateStatusChangedAt(
      @Param("id") Long id, @Param("statusChangedAt") Instant statusChangedAt);

  /** Sets only deployedAt, bypassing the {@code @Version} check like the update above. */
  @Modifying
  @Query("UPDATE Environment e SET e.deployedAt = :deployedAt WHERE e.id = :id")
  int updateDeployedAt(@Param("id") Long id, @Param("deployedAt") OffsetDateTime deployedAt);

  /**
   * Row lock taken by a change of the deployment method and by the creation of a deployment, so
   * the two are serialized. The method condition is evaluated by the locking query itself, so it
   * reflects a change committed while waiting for the lock; empty means the method differs.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT e FROM Environment e WHERE e.id = :id AND e.deploymentMethod = :method")
  Optional<Environment> lockIfDeploymentMethod(
      @Param("id") Long id, @Param("method") Environment.DeploymentMethod method);

  /** The row lock of {@link #lockIfDeploymentMethod}, regardless of the method. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT e FROM Environment e WHERE e.id = :id")
  Optional<Environment> lockById(@Param("id") Long id);

  List<Environment> findByRepository(GitRepository repository);

  @Query("SELECT e FROM Environment e "
      + "WHERE e.repository.repositoryId = :repositoryId AND e.name = :name")
  Optional<Environment> findByRepoIdAndName(Long repositoryId, String name);

  Environment findByNameAndRepository(String environmentName, GitRepository repository);

  List<Environment> findByRepositoryRepositoryIdOrderByCreatedAtDesc(Long repositoryId);

  // Explicit per-repository scoped finders (Option B: replaces the ambient gitRepositoryFilter).
  List<Environment> findByRepositoryRepositoryIdOrderByNameAsc(Long repositoryId);

  List<Environment> findByEnabledTrueAndRepositoryRepositoryIdOrderByNameAsc(Long repositoryId);

  Optional<Environment> findByIdAndRepositoryRepositoryId(Long id, Long repositoryId);

  @Query("SELECT DISTINCT e FROM Environment e "
      + "LEFT JOIN FETCH e.statusHistory es "
      + "WHERE (es is NULL OR es.checkTimestamp = "
      + "(SELECT MAX(es2.checkTimestamp) FROM EnvironmentStatus es2 WHERE es2.environment = e))"
      + "AND e.statusCheckType IS NOT NULL")
  List<Environment> findByStatusCheckTypeIsNotNullWithLatestStatus();

  List<Environment> findByLockedTrue();

  List<Environment> findByRepositoryRepositoryIdAndLockedTrue(Long repositoryId);
}
