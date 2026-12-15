package de.tum.cit.aet.helios.agent.dto;

/**
 * A deployment job handed to an agent. The playbook location is the snapshot taken when the
 * deployment was requested; it is null for rows queued before locations were recorded.
 */
public record JobDto(
    Long jobId,
    String environmentName,
    String commitSha,
    String requestedBy,
    String playbookRepository,
    String playbookBranch,
    String playbookPath) {}
