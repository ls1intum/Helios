package de.tum.cit.aet.helios.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.gitrepo.GitRepository;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.nats.NatsNotificationPublisherService;
import de.tum.cit.aet.helios.notification.email.DeploymentApprovalRequestPayload;
import de.tum.cit.aet.helios.notification.email.DeploymentFailurePayload;
import de.tum.cit.aet.helios.pullrequest.PullRequest;
import de.tum.cit.aet.helios.user.User;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
class DeploymentNotificationServiceTest {

  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

  @Mock private NatsNotificationPublisherService notificationPublisherService;
  @Mock private EnvironmentRepository environmentRepository;
  @InjectMocks private DeploymentNotificationService service;

  private HeliosDeployment deployment;
  private User creator;

  @BeforeEach
  void setUp() {
    GitRepository repository = new GitRepository();
    repository.setRepositoryId(42L);
    repository.setNameWithOwner("ls1intum/repo");
    Environment environment = new Environment();
    environment.setId(3L);
    environment.setName("staging-1");
    environment.setRepository(repository);
    lenient().when(environmentRepository.findById(3L)).thenReturn(Optional.of(environment));
    creator = user(1L, "bob");
    deployment = new HeliosDeployment();
    deployment.setId(7L);
    deployment.setEnvironment(environment);
    deployment.setCreator(creator);
    deployment.setBranchName("feat/<x>");
    deployment.setSourceBranchName("feat/<x>");
    deployment.setSha(SHA);
  }

  @AfterEach
  void clearSynchronization() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  private static User user(long id, String login) {
    User user = new User();
    user.setId(id);
    user.setLogin(login);
    return user;
  }

  /** Simulates an active transaction: synchronizations are collected, not run. */
  private static void beginTransaction() {
    TransactionSynchronizationManager.initSynchronization();
  }

  private static void commit() {
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);
  }

  @Test
  void notifyReviewers_sendsTheApprovalRequestToEachReviewerAfterCommit() {
    User alice = user(2L, "alice");
    User carol = user(3L, "carol");
    beginTransaction();

    service.notifyReviewers(deployment, List.of(alice, carol));

    verifyNoInteractions(notificationPublisherService);
    commit();
    DeploymentApprovalRequestPayload expected =
        new DeploymentApprovalRequestPayload(
            "alice", "staging-1", "ls1intum/repo", "42", "7", "bob", "feat/&lt;x&gt;", SHA);
    verify(notificationPublisherService).send(alice, expected);
    verify(notificationPublisherService)
        .send(
            carol,
            new DeploymentApprovalRequestPayload(
                "carol", "staging-1", "ls1intum/repo", "42", "7", "bob", "feat/&lt;x&gt;", SHA));
  }

  @Test
  void notifyReviewers_rolledBack_sendsNothing() {
    beginTransaction();

    service.notifyReviewers(deployment, List.of(user(2L, "alice")));
    // a rollback never calls afterCommit
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

    verifyNoInteractions(notificationPublisherService);
  }

  @Test
  void notifyReviewers_withoutReviewers_sendsNothing() {
    beginTransaction();

    service.notifyReviewers(deployment, List.of());

    assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
    verifyNoInteractions(notificationPublisherService);
  }

  @Test
  void notifyDeploymentFailed_sendsTheFailureToTheCreatorAfterCommit() {
    PullRequest pullRequest = new PullRequest();
    pullRequest.setNumber(12);
    deployment.setPullRequest(pullRequest);
    beginTransaction();

    service.notifyDeploymentFailed(deployment);

    verifyNoInteractions(notificationPublisherService);
    commit();
    verify(notificationPublisherService)
        .send(
            creator,
            new DeploymentFailurePayload(
                "bob", "feat/&lt;x&gt;", "12", "staging-1", "42", "ls1intum/repo"));
  }

  @Test
  void notifyDeploymentFailed_withoutPullRequest_sendsAnEmptyPullRequest() {
    service.notifyDeploymentFailed(deployment);

    verify(notificationPublisherService)
        .send(
            creator,
            new DeploymentFailurePayload(
                "bob", "feat/&lt;x&gt;", "", "staging-1", "42", "ls1intum/repo"));
  }

  @Test
  void notifyDeploymentFailed_withoutCreator_sendsNothing() {
    deployment.setCreator(null);

    service.notifyDeploymentFailed(deployment);

    verify(notificationPublisherService, never()).send(any(), any());
  }
}
