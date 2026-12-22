package de.tum.cit.aet.helios.environment.github;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.github.sync.GitHubDataSyncOrchestrator;
import de.tum.cit.aet.helios.gitrepo.GitRepoRepository;
import de.tum.cit.aet.helios.gitrepo.GitRepository;
import java.io.StringReader;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.kohsuke.github.GHEventPayload;
import org.kohsuke.github.GitHub;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class GitHubDeploymentStatusMessageHandlerTest {

  private static final long REPOSITORY_ID = 42L;

  @Mock private GitRepoRepository gitRepoRepository;
  @Mock private EnvironmentRepository environmentRepository;
  @Mock private GitHubDataSyncOrchestrator orchestrator;

  @InjectMocks private GitHubDeploymentStatusMessageHandler handler;

  private final GitRepository repository = new GitRepository();

  @Test
  void unknownEnvironment_syncsTheEnvironmentsOfTheRepository() throws Exception {
    GHEventPayload.DeploymentStatus payload = payload("staging");
    givenKnownRepository();
    when(environmentRepository.findByNameAndRepository("staging", repository)).thenReturn(null);

    handler.handleInstalledRepositoryEvent(payload);

    verify(orchestrator).syncEnvironmentsOfRepository(payload.getRepository());
  }

  @Test
  void knownEnvironment_doesNotSync() throws Exception {
    givenKnownRepository();
    when(environmentRepository.findByNameAndRepository("staging", repository))
        .thenReturn(new Environment());

    handler.handleInstalledRepositoryEvent(payload("staging"));

    verify(orchestrator, never()).syncEnvironmentsOfRepository(any());
  }

  @Test
  void unknownRepository_isIgnored() throws Exception {
    when(gitRepoRepository.findByRepositoryId(REPOSITORY_ID)).thenReturn(Optional.empty());

    handler.handleInstalledRepositoryEvent(payload("staging"));

    verifyNoInteractions(environmentRepository, orchestrator);
  }

  @Test
  void deploymentWithoutEnvironment_isIgnored() throws Exception {
    handler.handleInstalledRepositoryEvent(payload(""));

    verifyNoInteractions(gitRepoRepository, environmentRepository, orchestrator);
  }

  private void givenKnownRepository() {
    when(gitRepoRepository.findByRepositoryId(REPOSITORY_ID)).thenReturn(Optional.of(repository));
  }

  private static GHEventPayload.DeploymentStatus payload(String environmentName)
      throws Exception {
    String json =
        """
        {
          "action": "created",
          "deployment_status": {"id": 2, "state": "success"},
          "deployment": {"id": 1, "environment": "%s"},
          "repository": {"id": %d, "full_name": "ls1intum/repo-a"}
        }
        """
            .formatted(environmentName, REPOSITORY_ID);
    try (StringReader reader = new StringReader(json)) {
      return GitHub.offline().parseEventPayload(reader, GHEventPayload.DeploymentStatus.class);
    }
  }
}
