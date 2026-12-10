package de.tum.cit.aet.helios.agent.dto;

import jakarta.validation.constraints.NotBlank;
import java.util.Set;

public record CreateAgentRequest(@NotBlank String name, Set<Long> environmentIds) {}
