package de.tum.cit.aet.helios.agent.dto;

import java.time.OffsetDateTime;
import java.util.Set;

public record AgentDto(
    Long id,
    String name,
    boolean enabled,
    OffsetDateTime lastSeenAt,
    boolean online,
    Set<Long> environmentIds) {}
