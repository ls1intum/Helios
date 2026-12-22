package de.tum.cit.aet.helios.workflow;

import de.tum.cit.aet.helios.gitrepo.GitRepository;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface WorkflowRepository extends JpaRepository<Workflow, Long> {
  List<Workflow> findByRepository(GitRepository repository);

  List<Workflow> findByRepositoryRepositoryIdOrderByCreatedAtDesc(Long repositoryId);

  List<Workflow> findByStateOrderByCreatedAtDesc(Workflow.State state);

  // Explicit per-repository scoped finders (Option B).
  List<Workflow> findByStateAndRepositoryRepositoryIdOrderByCreatedAtDesc(
      Workflow.State state, Long repositoryId);

  Optional<Workflow> findByIdAndRepositoryRepositoryId(Long id, Long repositoryId);

  List<Workflow> findByIdInAndRepositoryRepositoryId(Collection<Long> ids, Long repositoryId);
}
