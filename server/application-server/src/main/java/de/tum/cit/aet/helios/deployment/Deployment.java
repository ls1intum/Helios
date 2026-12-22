package de.tum.cit.aet.helios.deployment;

import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.github.BaseGitServiceEntity;
import de.tum.cit.aet.helios.pullrequest.PullRequest;
import de.tum.cit.aet.helios.user.User;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

/**
 * A GitHub deployment. Helios stopped ingesting them in 2.0.0; the rows are kept for history.
 */
@Entity
@Table(name = "deployment")
@Getter
@Setter
@NoArgsConstructor
@ToString
public class Deployment extends BaseGitServiceEntity {
  @ManyToOne
  @JoinColumn(name = "environment_id", nullable = false)
  private Environment environment;

  // PR associated with this deployment
  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "pull_request_id")
  private PullRequest pullRequest;

  @Column(name = "node_id")
  private String nodeId;

  private String url;

  // Enum to represent the current state of the deployment
  @Enumerated(EnumType.STRING)
  @Column(name = "state", nullable = true)
  private State state = State.UNKNOWN;

  @Column(name = "statuses_url")
  private String statusesUrl;

  private String sha;

  private String ref;

  private String task;

  private String environmentName;

  @ManyToOne
  @JoinColumn(name = "user_id")
  private User creator;

  @Column(name = "repository_url")
  private String repositoryUrl;

  /** Populated from webhook payloads only (before 2.0.0); the REST API did not expose it. */
  @Column(name = "workflow_run_id", nullable = true)
  private Long workflowRunId;

  // payload field is just empty JSON object

  public enum State {
    PENDING,
    WAITING,
    SUCCESS,
    ERROR,
    FAILURE,
    IN_PROGRESS,
    QUEUED,
    INACTIVE,
    CANCELLED,
    UNKNOWN; // Fallback for unmapped states
  }
}
