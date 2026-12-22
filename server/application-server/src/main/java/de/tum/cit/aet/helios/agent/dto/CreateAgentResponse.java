package de.tum.cit.aet.helios.agent.dto;

/** The enrollment token is shown only in this response. */
public record CreateAgentResponse(Long id, String name, String enrollmentToken) {}
