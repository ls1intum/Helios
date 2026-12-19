package de.tum.cit.aet.helios.agent.dto;

/** Answer to log and status calls: whether the deployment should be cancelled. */
public record CancelFlagResponse(boolean cancelRequested) {}
