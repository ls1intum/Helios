package de.tum.cit.aet.helios.agent.dto;

import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;

/** Terminal status reported by an agent. */
public record JobStatusRequest(HeliosDeployment.Status status) {}
