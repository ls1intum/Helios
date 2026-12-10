package de.tum.cit.aet.helios.agent.dto;

import java.util.List;

/** Output lines of a job; an empty list is a heartbeat. */
public record JobLogRequest(List<String> lines) {}
