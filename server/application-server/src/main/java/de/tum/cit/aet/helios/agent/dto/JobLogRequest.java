package de.tum.cit.aet.helios.agent.dto;

import java.util.List;

/**
 * Output lines of a job; an empty list is a heartbeat. {@code phase} is the step the agent is in,
 * absent while it is still preparing (and from agents that do not report it).
 */
public record JobLogRequest(List<String> lines, Phase phase) {

  /** Steps of a job that Helios shows as progress. */
  public enum Phase {
    /** The playbook is running: the DEPLOYMENT step. */
    RUNNING
  }
}
