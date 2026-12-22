package de.tum.cit.aet.helios.deployment;

import java.util.List;

/** The stored playbook log of an agent deployment. */
public record DeploymentLogResponse(List<String> lines, boolean truncated) {}
