package de.tum.cit.aet.helios.deployment;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;

/**
 * Request object for canceling a deployment. Exactly one of the two ids must be set.
 *
 * @param workflowRunId GitHub workflow run ID to cancel
 * @param heliosDeploymentId id of an agent deployment (no workflow run exists for those)
 */
public record CancelDeploymentRequest(Long workflowRunId, Long heliosDeploymentId) {

  @JsonIgnore
  @AssertTrue(message = "Exactly one of workflowRunId and heliosDeploymentId must be set")
  public boolean isExactlyOneIdSet() {
    return (workflowRunId == null) != (heliosDeploymentId == null);
  }
}
