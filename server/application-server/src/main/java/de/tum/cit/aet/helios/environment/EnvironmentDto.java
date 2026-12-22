package de.tum.cit.aet.helios.environment;

import com.fasterxml.jackson.annotation.JsonProperty;
import de.tum.cit.aet.helios.deployment.LatestDeploymentUnion;
import de.tum.cit.aet.helios.deployment.LatestDeploymentUnion.DeploymentType;
import de.tum.cit.aet.helios.environment.status.EnvironmentStatus;
import de.tum.cit.aet.helios.environment.status.LifecycleState;
import de.tum.cit.aet.helios.environment.status.StatusCheckType;
import de.tum.cit.aet.helios.gitrepo.RepositoryInfoDto;
import de.tum.cit.aet.helios.heliosdeployment.DeploymentDurationEstimate;
import de.tum.cit.aet.helios.user.UserInfoDto;
import de.tum.cit.aet.helios.workflow.WorkflowDto;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.lang.NonNull;

public record EnvironmentDto(
    RepositoryInfoDto repository,
    @NonNull Long id,
    @NonNull String name,
    String displayName,
    boolean locked,
    String url,
    String htmlUrl,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    boolean enabled,
    List<String> installedApps,
    String description,
    String serverUrl,
    StatusCheckType statusCheckType,
    String statusUrl,
    String deploymentWorkflowBranch,
    List<WorkflowDto> requiredPreDeploymentWorkflows,
    EnvironmentDeployment latestDeployment,
    EnvironmentStatusDto latestStatus,
    UserInfoDto lockedBy,
    OffsetDateTime lockedAt,
    Environment.Type type,
    WorkflowDto deploymentWorkflow,
    Long lockExpirationThreshold,
    Long lockReservationThreshold,
    OffsetDateTime lockWillExpireAt,
    OffsetDateTime lockReservationWillExpireAt,
    // Output only: every environment uses the Helios Runner, and an update ignores this field.
    @Schema(accessMode = Schema.AccessMode.READ_ONLY) Environment.DeploymentMethod deploymentMethod,
    Boolean agentOnline,
    PlaybookLocationDto playbookOverride,
    PlaybookLocationDto effectivePlaybook,
    Boolean effectivePlaybookIsDefault) {

  /**
   * A Helios Runner playbook location. On update, {@code htmlUrl} is ignored; null leaves the
   * override unchanged and all three fields empty clear it.
   */
  public static record PlaybookLocationDto(
      String repository, String branch, String path, String htmlUrl) {
    public static PlaybookLocationDto fromPlaybookLocation(PlaybookLocation location) {
      return new PlaybookLocationDto(
          location.repository(), location.branch(), location.path(), location.htmlUrl());
    }
  }

  public static record EnvironmentStatusDto(
      @NonNull Long id,
      @NonNull Boolean success,
      LifecycleState state,
      @NonNull Integer httpStatusCode,
      @NonNull Instant checkedAt,
      @NonNull StatusCheckType checkType,
      Map<String, Object> metadata) {
    public static EnvironmentStatusDto fromEnvironmentStatus(EnvironmentStatus environment) {
      return new EnvironmentStatusDto(
          environment.getId(),
          environment.isSuccess(),
          environment.getState(),
          environment.getHttpStatusCode(),
          environment.getCheckTimestamp(),
          environment.getCheckType(),
          environment.getMetadata());
    }
  }

  /** This is the DTO for the "latestDeployment" portion inside EnvironmentDto. */
  @Getter
  @AllArgsConstructor
  public static class EnvironmentDeployment {
    @NonNull private final Long id;
    private final String url;
    private final LatestDeploymentUnion.State state;
    private final String statusesUrl;
    private final String sha;
    private final String ref;
    private final String task;
    private final String workflowRunHtmlUrl;
    private final String prName;
    private final UserInfoDto user;
    private final Integer pullRequestNumber;
    private final OffsetDateTime createdAt;
    private final OffsetDateTime updatedAt;
    @Schema(type = "string", format = "date-time")
    private final OffsetDateTime statusUpdatedAt;
    private final OffsetDateTime deployJobStartedAt;
    private final OffsetDateTime workflowStartedAt;
    @NonNull private final DeploymentType type;
    private final Integer estimatedPreDeployDurationSeconds;
    private final Integer estimatedDeployDurationSeconds;
    /** True once a cancellation of a running Helios Runner deployment was requested. */
    private final Boolean cancelRequested;
    @Getter(AccessLevel.NONE)
    private final DeploymentTimerDto timer;

    @JsonProperty("timer")
    @Schema(implementation = DeploymentTimerDto.class)
    public DeploymentTimerDto getTimer() {
      return timer;
    }

    /** Builds an EnvironmentDeployment from a LatestDeploymentUnion. */
    public static EnvironmentDeployment fromUnion(
        LatestDeploymentUnion union,
        DeploymentDurationEstimate estimate) {
      Integer estimatedPreDeploy = null;
      Integer estimatedDeploy = null;
      if (estimate != null) {
        estimatedPreDeploy =
            estimate.medianPreDeployDurationSeconds() != null
                ? (int) Math.round(estimate.medianPreDeployDurationSeconds())
                : null;
        estimatedDeploy =
            estimate.medianDeployDurationSeconds() != null
                ? (int) Math.round(estimate.medianDeployDurationSeconds())
                : null;
      }
      return new EnvironmentDeployment(
          union.getId(),
          union.getUrl(),
          union.getState(),
          union.getStatusesUrl(),
          union.getSha(),
          union.getRef(),
          union.getTask(),
          union.getWorkflowRunHtmlUrl(),
          union.getPullRequestName(),
          UserInfoDto.fromUser(union.getCreator()),
          union.getPullRequestNumber(),
          union.getCreatedAt(),
          union.getUpdatedAt(),
          union.getStatusUpdatedAt(),
          union.getDeployJobStartedAt(),
          union.getWorkflowStartedAt(),
          union.getType(),
          estimatedPreDeploy,
          estimatedDeploy,
          union.getCancelRequested(),
          DeploymentTimerMapper.fromUnion(union, estimate));
    }

  }

  /**
   * Main factory method that takes an Environment plus a LatestDeploymentUnion (which might be
   * real, helios, or none).
   */
  public static EnvironmentDto fromEnvironment(
      Environment environment,
      LatestDeploymentUnion latestUnion,
      Optional<EnvironmentStatus> latestStatus) {
    return fromEnvironment(environment, latestUnion, latestStatus, null);
  }

  /**
   * Main factory method that includes deployment duration estimates for the timer display.
   */
  public static EnvironmentDto fromEnvironment(
      Environment environment,
      LatestDeploymentUnion latestUnion,
      Optional<EnvironmentStatus> latestStatus,
      DeploymentDurationEstimate estimate) {
    return fromEnvironment(environment, latestUnion, latestStatus, estimate, null);
  }

  /** Like above, with whether an agent serving the environment is online (null when unknown). */
  public static EnvironmentDto fromEnvironment(
      Environment environment,
      LatestDeploymentUnion latestUnion,
      Optional<EnvironmentStatus> latestStatus,
      DeploymentDurationEstimate estimate,
      Boolean agentOnline) {
    return fromEnvironment(environment, latestUnion, latestStatus, estimate, agentOnline, null);
  }

  /**
   * Like above, with the project default playbook location. A null default (the overloads above)
   * leaves all playbook fields null, so a DTO never shows an effective playbook ignoring it.
   */
  public static EnvironmentDto fromEnvironment(
      Environment environment,
      LatestDeploymentUnion latestUnion,
      Optional<EnvironmentStatus> latestStatus,
      DeploymentDurationEstimate estimate,
      Boolean agentOnline,
      Optional<PlaybookLocation> projectDefaultPlaybook) {
    // If union is null or none(), we won't have a 'latestDeployment'
    EnvironmentDeployment envDeployment = null;
    if (latestUnion != null && !latestUnion.isNone()) {
      envDeployment =
          EnvironmentDeployment.fromUnion(latestUnion, estimate);
    }

    Optional<PlaybookLocation> playbookOverride =
        projectDefaultPlaybook == null ? Optional.empty() : environment.getPlaybookOverride();
    Optional<PlaybookLocation> effectivePlaybook =
        projectDefaultPlaybook == null
            ? Optional.empty()
            : playbookOverride.or(() -> projectDefaultPlaybook);

    return new EnvironmentDto(
        RepositoryInfoDto.fromRepository(environment.getRepository()),
        environment.getId(),
        environment.getName(),
        environment.getDisplayName(),
        environment.isLocked(),
        environment.getUrl(),
        environment.getHtmlUrl(),
        environment.getCreatedAt(),
        environment.getUpdatedAt(),
        environment.isEnabled(),
        environment.getInstalledApps(),
        environment.getDescription(),
        environment.getServerUrl(),
        environment.getStatusCheckType(),
        environment.getStatusUrl(),
        environment.getDeploymentWorkflowBranch(),
        environment.getRequiredPreDeploymentWorkflows() != null
            ? environment.getRequiredPreDeploymentWorkflows().stream()
                .map(WorkflowDto::fromWorkflow)
                .toList()
            : List.of(),
        envDeployment,
        latestStatus.map(EnvironmentStatusDto::fromEnvironmentStatus).orElse(null),
        UserInfoDto.fromUser(environment.getLockedBy()),
        environment.getLockedAt(),
        environment.getType(),
        environment.getDeploymentWorkflow() != null
            ? WorkflowDto.fromWorkflow(environment.getDeploymentWorkflow())
            : null,
        environment.getLockExpirationThreshold(),
        environment.getLockReservationThreshold(),
        environment.getLockWillExpireAt(),
        environment.getLockReservationExpiresAt(),
        environment.getDeploymentMethod(),
        agentOnline,
        playbookOverride.map(PlaybookLocationDto::fromPlaybookLocation).orElse(null),
        effectivePlaybook.map(PlaybookLocationDto::fromPlaybookLocation).orElse(null),
        effectivePlaybook.isPresent() ? playbookOverride.isEmpty() : null);
  }

  /** Overload if you just want to create an EnvironmentDto with no "latestDeployment" info. */
  public static EnvironmentDto fromEnvironment(Environment environment) {
    return EnvironmentDto.fromEnvironment(
        environment, LatestDeploymentUnion.none(), Optional.empty(), null);
  }
}
