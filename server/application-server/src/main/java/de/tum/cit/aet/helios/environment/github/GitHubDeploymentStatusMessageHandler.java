package de.tum.cit.aet.helios.environment.github;

import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.github.GitHubMessageHandler;
import de.tum.cit.aet.helios.github.sync.GitHubDataSyncOrchestrator;
import de.tum.cit.aet.helios.gitrepo.GitRepoRepository;
import de.tum.cit.aet.helios.gitrepo.GitRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.kohsuke.github.GHEvent;
import org.kohsuke.github.GHEventPayload;
import org.kohsuke.github.GHRepository;
import org.springframework.stereotype.Component;

/**
 * Picks up new GitHub environments as soon as something deploys to them. GitHub sends no webhook
 * when an environment is created, but a workflow job that targets an environment creates it and
 * reports a {@code deployment_status}. The GitHub deployment itself is not stored: since Helios
 * 2.0.0 every deployment runs on the Helios Runner.
 */
@Component
@Log4j2
@RequiredArgsConstructor
public class GitHubDeploymentStatusMessageHandler
    extends GitHubMessageHandler<GHEventPayload.DeploymentStatus> {

  private final GitRepoRepository gitRepoRepository;
  private final EnvironmentRepository environmentRepository;
  private final GitHubDataSyncOrchestrator gitHubDataSyncOrchestrator;

  @Override
  protected Class<GHEventPayload.DeploymentStatus> getPayloadClass() {
    return GHEventPayload.DeploymentStatus.class;
  }

  @Override
  protected GHEvent getPayloadType() {
    return GHEvent.DEPLOYMENT_STATUS;
  }

  @Override
  protected void handleInstalledRepositoryEvent(GHEventPayload.DeploymentStatus eventPayload) {
    String environmentName = eventPayload.getDeployment().getEnvironment();
    if (environmentName == null || environmentName.isEmpty()) {
      return;
    }

    GHRepository ghRepository = eventPayload.getRepository();
    GitRepository repository =
        gitRepoRepository.findByRepositoryId(ghRepository.getId()).orElse(null);
    if (repository == null) {
      log.warn(
          "Repository {} not found in the database. Skipping deployment status event.",
          ghRepository.getFullName());
      return;
    }

    if (environmentRepository.findByNameAndRepository(environmentName, repository) != null) {
      return;
    }

    log.info(
        "Environment {} not found for repository {}. Syncing the environments of the repository.",
        environmentName,
        repository.getNameWithOwner());
    gitHubDataSyncOrchestrator.syncEnvironmentsOfRepository(ghRepository);
  }
}
