package de.tum.cit.aet.helios.heliosdeployment;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DeploymentLogChunkRepository extends JpaRepository<DeploymentLogChunk, Long> {

  List<DeploymentLogChunk> findByDeploymentIdOrderBySeq(Long deploymentId);

  Optional<DeploymentLogChunk> findTopByDeploymentIdOrderBySeqDesc(Long deploymentId);

  boolean existsByDeploymentIdAndText(Long deploymentId, String text);

  @Query(
      "SELECT COALESCE(SUM(LENGTH(c.text)), 0) FROM DeploymentLogChunk c "
          + "WHERE c.deployment.id = :deploymentId")
  long sumLengthByDeploymentId(@Param("deploymentId") Long deploymentId);
}
