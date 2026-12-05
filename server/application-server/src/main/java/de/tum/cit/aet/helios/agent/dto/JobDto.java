package de.tum.cit.aet.helios.agent.dto;

/** A deployment job handed to an agent. */
public record JobDto(Long jobId, String environmentName, String commitSha, String requestedBy) {}
