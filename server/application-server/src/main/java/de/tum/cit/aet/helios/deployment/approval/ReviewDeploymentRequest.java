package de.tum.cit.aet.helios.deployment.approval;

/**
 * Body for {@code POST /api/deployments/{id}/decline}. The {@code comment} lets the reviewer say
 * "wrong branch" or similar; it is accepted for compatibility but not stored.
 */
public record ReviewDeploymentRequest(String comment) {}
