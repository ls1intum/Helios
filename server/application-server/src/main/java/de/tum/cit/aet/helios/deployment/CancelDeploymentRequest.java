package de.tum.cit.aet.helios.deployment;

import jakarta.validation.constraints.NotNull;

/**
 * Request object for canceling a deployment.
 *
 * @param heliosDeploymentId id of the Helios Runner deployment to cancel
 */
public record CancelDeploymentRequest(@NotNull Long heliosDeploymentId) {}
