package de.tum.cit.aet.helios.deployment;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface DeploymentRepository extends JpaRepository<Deployment, Long> {
  List<Deployment> findByEnvironmentIdOrderByCreatedAtDesc(Long environmentId);

  @SuppressWarnings("checkstyle:MethodName")
  List<Deployment> findByPullRequest_IdOrderByCreatedAtDesc(Long pullRequestId);

  // Explicit per-repository scoped finders (Option B).
  List<Deployment> findByRepositoryRepositoryIdOrderByCreatedAtDesc(Long repositoryId);

  Optional<Deployment> findByIdAndRepositoryRepositoryId(Long id, Long repositoryId);

  List<Deployment> findByRepositoryRepositoryIdAndRefOrderByCreatedAtDesc(
      Long repositoryId, String ref);

  Optional<Deployment> findFirstByEnvironmentIdOrderByCreatedAtDesc(Long environmentId);
}
