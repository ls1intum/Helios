package de.tum.cit.aet.helios.deployment.approval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.tum.cit.aet.helios.auth.github.token.GitHubReauthRequiredException;
import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentService;
import de.tum.cit.aet.helios.environment.EnvironmentService.ReviewerResolution;
import de.tum.cit.aet.helios.github.GitHubReviewException;
import de.tum.cit.aet.helios.github.GitHubService;
import de.tum.cit.aet.helios.gitrepo.GitRepository;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeploymentRepository;
import de.tum.cit.aet.helios.permissions.TumIdentityPolicy;
import de.tum.cit.aet.helios.user.User;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

class DeploymentReviewActionServiceTest {

  @AfterEach
  void clearSecurityContext() {
    SecurityContextHolder.clearContext();
  }

  private static final long DEPLOYMENT_ID = 1L;
  private static final long WORKFLOW_RUN_ID = 9999L;
  private static final long ENV_ID = 7L;
  private static final String REPO = "ls1intum/Helios";
  private static final String REVIEWER = "alice";
  private static final String CREATOR = "bob";

  @Test
  void approvesAndStampsRowAndCallsGitHubWithSourceTaggedComment() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");

    DeploymentApprovalRequest row =
        f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER));

    assertEquals(DeploymentApprovalRequest.State.APPROVED, row.getState());
    assertEquals(DeploymentApprovalRequest.Via.IN_APP, row.getVia());
    verify(f.gitHubService)
        .approveDeploymentOnBehalfOfUser(
            eq(REPO),
            eq(WORKFLOW_RUN_ID),
            eq(ENV_ID),
            eq(REVIEWER),
            contains("via Helios (in-app)"));
  }

  @Test
  void declineCallsRejectAndAppendsUserComment() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");

    final DeploymentApprovalRequest row =
        f.service().declineAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER), "wrong branch");

    ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
    verify(f.gitHubService)
        .rejectDeploymentOnBehalfOfUser(
            eq(REPO), eq(WORKFLOW_RUN_ID), eq(ENV_ID), eq(REVIEWER), commentCaptor.capture());
    assertEquals(true, commentCaptor.getValue().contains("Declined by @alice"));
    assertEquals(true, commentCaptor.getValue().contains("wrong branch"));
    // The returned row reflects the finalised terminal state (mirrors the approve test).
    assertEquals(DeploymentApprovalRequest.State.DECLINED, row.getState());
    assertEquals(DeploymentApprovalRequest.Via.IN_APP, row.getVia());
  }

  @Test
  void rejectsCallWhenUserIsNotRequiredReviewer() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("bob", "carol"); // alice not listed

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));
    assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
    verify(f.gitHubService, never())
        .approveDeploymentOnBehalfOfUser(any(), anyLong(), any(), any(), any());
  }

  @Test
  void rejectsApprovalWhenPreventSelfReviewBlocksCreator() throws IOException {
    Fixture f = new Fixture();
    // Alice is both creator and reviewer, and preventSelfReview is on.
    f.heliosDeployment.setCreator(f.userWithLogin(REVIEWER));
    when(f.environmentService.resolveReviewers(ENV_ID))
        .thenReturn(Optional.of(new ReviewerResolution(true, Set.of(REVIEWER, "bob"), Set.of())));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));
    assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
    verify(f.gitHubService, never())
        .approveDeploymentOnBehalfOfUser(any(), anyLong(), any(), any(), any());
  }

  @Test
  void conflictsWhenDeploymentAlreadyResolved() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    DeploymentApprovalRequest already = new DeploymentApprovalRequest();
    already.setState(DeploymentApprovalRequest.State.APPROVED);
    when(f.approvalRequestRepository.findByHeliosDeployment(f.heliosDeployment))
        .thenReturn(List.of(already));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));
    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
  }

  @Test
  void conflictsWhenDeploymentHasNoWorkflowRunId() {
    Fixture f = new Fixture();
    f.heliosDeployment.setWorkflowRunId(null);

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));
    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
  }

  @Test
  void conflictsWhenEnvironmentHasNoReviewerRule() {
    Fixture f = new Fixture();
    when(f.environmentService.resolveReviewers(ENV_ID)).thenReturn(Optional.empty());

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));
    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
  }

  @Test
  void marksFailedAtGitHubAndReturnsBadGatewayWhenGitHubCallThrows() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    doThrow(new IOException("HTTP 500"))
        .when(f.gitHubService)
        .approveDeploymentOnBehalfOfUser(
            anyString(), anyLong(), any(), anyString(), anyString());

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));
    assertEquals(HttpStatus.BAD_GATEWAY, e.getStatusCode());

    ArgumentCaptor<DeploymentApprovalRequest> rowCaptor =
        ArgumentCaptor.forClass(DeploymentApprovalRequest.class);
    verify(f.approvalRequestRepository).save(rowCaptor.capture());
    assertEquals(
        DeploymentApprovalRequest.State.FAILED_AT_GITHUB, rowCaptor.getValue().getState());
  }

  @Test
  void returnsActionableExpiredAuthMessageWhenGitHubRejectsWith401() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    doThrow(new GitHubReviewException(401, "GitHub pending-deployment approved failed: HTTP 401"))
        .when(f.gitHubService)
        .approveDeploymentOnBehalfOfUser(
            anyString(), anyLong(), any(), anyString(), anyString());

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));

    // Still 502 (upstream failure, not a Helios auth failure) but with a reviewer-actionable
    // reason rather than the raw "HTTP 401".
    assertEquals(HttpStatus.BAD_GATEWAY, e.getStatusCode());
    assertEquals(true, e.getReason().contains("expired"));
    assertEquals(true, e.getReason().contains("sign in again"));

    ArgumentCaptor<DeploymentApprovalRequest> rowCaptor =
        ArgumentCaptor.forClass(DeploymentApprovalRequest.class);
    verify(f.approvalRequestRepository).save(rowCaptor.capture());
    assertEquals(
        DeploymentApprovalRequest.State.FAILED_AT_GITHUB, rowCaptor.getValue().getState());
  }

  @Test
  void returnsSignInAgainMessageWhenGitHubTokenCannotBeRefreshed() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    doThrow(new GitHubReauthRequiredException("bad_refresh_token"))
        .when(f.gitHubService)
        .approveDeploymentOnBehalfOfUser(
            anyString(), anyLong(), any(), anyString(), anyString());

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));

    assertEquals(HttpStatus.BAD_GATEWAY, e.getStatusCode());
    assertEquals(true, e.getReason().contains("sign in again"));
  }

  /** A row left behind by the old expired-token outage, as found on production. */
  private static DeploymentApprovalRequest failedRowFor(Fixture f, String login) {
    DeploymentApprovalRequest row = new DeploymentApprovalRequest();
    row.setId(31L);
    row.setHeliosDeployment(f.heliosDeployment);
    row.setReviewerLogin(login);
    row.setState(DeploymentApprovalRequest.State.FAILED_AT_GITHUB);
    when(f.approvalRequestRepository.findByHeliosDeployment(f.heliosDeployment))
        .thenReturn(List.of(row));
    when(f.approvalRequestRepository.lockByDeploymentAndReviewerLogin(eq(DEPLOYMENT_ID), any()))
        .thenReturn(java.util.Optional.of(row));
    return row;
  }

  private static void githubRejectsReviewWith422(Fixture f) throws IOException {
    doThrow(new GitHubReviewException(422, "GitHub pending-deployment approved failed: HTTP 422"))
        .when(f.gitHubService)
        .approveDeploymentOnBehalfOfUser(anyString(), anyLong(), any(), anyString(), anyString());
  }

  @Test
  void archivesRequestAndReportsConflictWhenRunIsNoLongerWaiting() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    DeploymentApprovalRequest row = failedRowFor(f, REVIEWER);
    githubRejectsReviewWith422(f);
    when(f.gitHubService.getWorkflowRunState(REPO, WORKFLOW_RUN_ID))
        .thenReturn(
            java.util.Optional.of(
                new GitHubService.WorkflowRunState(
                    "completed", "cancelled", java.time.OffsetDateTime.now())));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));

    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
    assertEquals(DeploymentReviewActionService.NO_LONGER_WAITING_MESSAGE, e.getReason());
    assertEquals(DeploymentApprovalRequest.State.EXPIRED, row.getState());
    assertNotNull(row.getRespondedAt());
  }

  @Test
  void treatsRunMissingOnGitHubAsNoLongerWaiting() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    DeploymentApprovalRequest row = failedRowFor(f, REVIEWER);
    githubRejectsReviewWith422(f);
    when(f.gitHubService.getWorkflowRunState(REPO, WORKFLOW_RUN_ID))
        .thenReturn(java.util.Optional.empty());

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));

    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
    assertEquals(DeploymentApprovalRequest.State.EXPIRED, row.getState());
  }

  @Test
  void keepsRequestAndExplainsWhenRunIsStillWaitingButGitHubRefuses() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    DeploymentApprovalRequest row = failedRowFor(f, REVIEWER);
    githubRejectsReviewWith422(f);
    when(f.gitHubService.getWorkflowRunState(REPO, WORKFLOW_RUN_ID))
        .thenReturn(
            java.util.Optional.of(
                new GitHubService.WorkflowRunState(
                    "waiting", null, java.time.OffsetDateTime.now())));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));

    assertEquals(HttpStatus.BAD_GATEWAY, e.getStatusCode());
    assertEquals(true, e.getReason().contains("protection rules"));
    assertEquals(DeploymentApprovalRequest.State.FAILED_AT_GITHUB, row.getState());
  }

  @Test
  void doesNotGuessStaleWhenGitHubReportsNoRunStatus() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    DeploymentApprovalRequest row = failedRowFor(f, REVIEWER);
    githubRejectsReviewWith422(f);
    when(f.gitHubService.getWorkflowRunState(REPO, WORKFLOW_RUN_ID))
        .thenReturn(
            java.util.Optional.of(
                new GitHubService.WorkflowRunState(null, null, java.time.OffsetDateTime.now())));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));

    assertEquals(HttpStatus.BAD_GATEWAY, e.getStatusCode());
    assertEquals(DeploymentApprovalRequest.State.FAILED_AT_GITHUB, row.getState());
  }

  @Test
  void doesNotGuessStaleWhenTheRunStateCannotBeChecked() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    DeploymentApprovalRequest row = failedRowFor(f, REVIEWER);
    githubRejectsReviewWith422(f);
    when(f.gitHubService.getWorkflowRunState(REPO, WORKFLOW_RUN_ID))
        .thenThrow(new IOException("GitHub unreachable"));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));

    assertEquals(HttpStatus.BAD_GATEWAY, e.getStatusCode());
    assertEquals(DeploymentApprovalRequest.State.FAILED_AT_GITHUB, row.getState());
  }

  @Test
  void consumesSiblingPendingRowsAfterSuccessfulApproval() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    DeploymentApprovalRequest sibling = new DeploymentApprovalRequest();
    sibling.setId(99L);
    sibling.setReviewerLogin("bob");
    sibling.setState(DeploymentApprovalRequest.State.PENDING);
    List<DeploymentApprovalRequest> existing = new ArrayList<>();
    existing.add(sibling);
    when(f.approvalRequestRepository.findByHeliosDeployment(f.heliosDeployment))
        .thenReturn(existing);

    f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER));

    // The sibling row should now be CONSUMED_BY_OTHER.
    assertEquals(DeploymentApprovalRequest.State.CONSUMED_BY_OTHER, sibling.getState());
  }

  // ---- AGENT deployments: Helios-native approvals ----

  @Test
  void approve_agentDeployment_queuesWithoutCallingGitHub() throws IOException {
    Fixture f = new Fixture();
    f.agentWaiting();
    f.reviewersAre("alice", "bob");
    f.authorities("ROLE_TUM");

    DeploymentApprovalRequest row =
        f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER));

    assertEquals(DeploymentApprovalRequest.State.APPROVED, row.getState());
    assertEquals(HeliosDeployment.Status.QUEUED, f.heliosDeployment.getStatus());
    assertNotNull(f.heliosDeployment.getStatusUpdatedAt());
    verify(f.gitHubService, never())
        .approveDeploymentOnBehalfOfUser(any(), anyLong(), any(), any(), any());
  }

  @Test
  void decline_agentDeployment_cancels() throws IOException {
    Fixture f = new Fixture();
    f.agentWaiting();
    f.reviewersAre("alice", "bob");
    f.authorities("ROLE_TUM");

    DeploymentApprovalRequest row =
        f.service().declineAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER), "no");

    assertEquals(DeploymentApprovalRequest.State.DECLINED, row.getState());
    assertEquals(HeliosDeployment.Status.CANCELLED, f.heliosDeployment.getStatus());
    verify(f.gitHubService, never())
        .rejectDeploymentOnBehalfOfUser(any(), anyLong(), any(), any(), any());
  }

  @Test
  void approve_agentDeployment_selfReviewBlocked() {
    Fixture f = new Fixture();
    f.agentWaiting();
    f.heliosDeployment.setCreator(f.userWithLogin(REVIEWER));
    when(f.environmentService.resolveReviewers(ENV_ID))
        .thenReturn(Optional.of(new ReviewerResolution(true, Set.of(REVIEWER, "bob"), Set.of())));
    f.authorities("ROLE_TUM");

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));
    assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
    assertEquals(HeliosDeployment.Status.WAITING, f.heliosDeployment.getStatus());
  }

  @Test
  void approve_agentDeployment_requiresTumRole() {
    Fixture f = new Fixture();
    f.agentWaiting();
    f.reviewersAre("alice", "bob");
    f.authorities("ROLE_WRITE");

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));
    assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
    assertEquals(HeliosDeployment.Status.WAITING, f.heliosDeployment.getStatus());

    // With the flag off the role is not needed.
    DeploymentReviewActionService relaxed = f.service(false);
    relaxed.approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER));
    assertEquals(HeliosDeployment.Status.QUEUED, f.heliosDeployment.getStatus());
  }

  @Test
  void approve_agentDeployment_secondReviewerGets409() {
    Fixture f = new Fixture();
    f.agentWaiting();
    f.reviewersAre("alice", "bob");
    f.authorities("ROLE_TUM");
    List<DeploymentApprovalRequest> rows = new ArrayList<>();
    when(f.approvalRequestRepository.findByHeliosDeployment(f.heliosDeployment))
        .thenReturn(rows);
    DeploymentApprovalRequest first =
        f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER));
    rows.add(first);

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin("bob")));
    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
  }

  @Test
  void approve_agentDeployment_staleRowOwnerRemovedFromReviewersGets403() {
    Fixture f = new Fixture();
    f.agentWaiting();
    f.reviewersAre("bob"); // alice was removed from the environment after queueing
    f.authorities("ROLE_TUM");
    DeploymentApprovalRequest stale = new DeploymentApprovalRequest();
    stale.setReviewerLogin(REVIEWER);
    stale.setState(DeploymentApprovalRequest.State.PENDING);
    when(f.approvalRequestRepository.findByHeliosDeployment(f.heliosDeployment))
        .thenReturn(List.of(stale));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER)));
    assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
    assertEquals(HeliosDeployment.Status.WAITING, f.heliosDeployment.getStatus());
  }

  @Test
  void approve_agentDeployment_linksUserOnReusedRowWithoutReviewer() {
    Fixture f = new Fixture();
    f.agentWaiting();
    f.reviewersAre("alice");
    f.authorities("ROLE_TUM");
    DeploymentApprovalRequest pending = new DeploymentApprovalRequest();
    pending.setReviewerLogin(REVIEWER);
    pending.setState(DeploymentApprovalRequest.State.PENDING);
    when(f.approvalRequestRepository.lockByDeploymentAndReviewerLogin(DEPLOYMENT_ID, REVIEWER))
        .thenReturn(Optional.of(pending));
    User alice = f.userWithLogin(REVIEWER);

    DeploymentApprovalRequest row = f.service().approveAsCurrentUser(DEPLOYMENT_ID, alice);

    assertEquals(alice, row.getReviewer());
  }

  @Test
  void githubDeployment_review_unchanged() throws IOException {
    Fixture f = new Fixture();
    f.reviewersAre("alice", "bob");
    f.authorities(); // no ROLE_TUM: GitHub path must not require it

    f.service().approveAsCurrentUser(DEPLOYMENT_ID, f.userWithLogin(REVIEWER));

    verify(f.gitHubService)
        .approveDeploymentOnBehalfOfUser(
            eq(REPO), eq(WORKFLOW_RUN_ID), eq(ENV_ID), eq(REVIEWER), any());
    assertEquals(HeliosDeployment.Status.WAITING, f.heliosDeployment.getStatus());
  }

  /** Wires the service's collaborators as bare mocks; each test stubs only what it needs. */
  private static final class Fixture {
    final HeliosDeploymentRepository heliosDeploymentRepository =
        mock(HeliosDeploymentRepository.class);
    final DeploymentApprovalRequestRepository approvalRequestRepository =
        mock(DeploymentApprovalRequestRepository.class);
    final EnvironmentService environmentService = mock(EnvironmentService.class);
    final GitHubService gitHubService = mock(GitHubService.class);

    final HeliosDeployment heliosDeployment = newHeliosDeployment();

    Fixture() {
      when(heliosDeploymentRepository.findByIdForUpdate(DEPLOYMENT_ID))
          .thenReturn(Optional.of(heliosDeployment));
      when(heliosDeploymentRepository.save(any(HeliosDeployment.class)))
          .thenAnswer(inv -> inv.getArgument(0));
      when(approvalRequestRepository.findByHeliosDeployment(heliosDeployment))
          .thenReturn(List.of());
      when(approvalRequestRepository.lockByDeploymentAndReviewerLogin(eq(DEPLOYMENT_ID), any()))
          .thenReturn(Optional.empty());
      when(approvalRequestRepository.save(any(DeploymentApprovalRequest.class)))
          .thenAnswer(inv -> inv.getArgument(0));
    }

    DeploymentReviewActionService service() {
      return service(true);
    }

    DeploymentReviewActionService service(boolean requireTum) {
      return new DeploymentReviewActionService(
          heliosDeploymentRepository,
          approvalRequestRepository,
          environmentService,
          gitHubService,
          new TumIdentityPolicy(requireTum, "tum"));
    }

    void agentWaiting() {
      heliosDeployment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
      heliosDeployment.setWorkflowRunId(null);
      heliosDeployment.setStatus(HeliosDeployment.Status.WAITING);
    }

    void authorities(String... roles) {
      SecurityContextHolder.getContext()
          .setAuthentication(
              new TestingAuthenticationToken("u", "p", roles.length == 0 ? new String[0] : roles));
    }

    void reviewersAre(String... logins) {
      when(environmentService.resolveReviewers(ENV_ID))
          .thenReturn(Optional.of(new ReviewerResolution(false, Set.of(logins), Set.of())));
    }

    User userWithLogin(String login) {
      User u = new User();
      u.setId(login.hashCode() & 0x7fffffffL);
      u.setLogin(login);
      return u;
    }

    private HeliosDeployment newHeliosDeployment() {
      HeliosDeployment d = new HeliosDeployment();
      d.setId(DEPLOYMENT_ID);
      // Historical GitHub deployment; agent tests switch the method explicitly.
      d.setDeploymentMethod(Environment.DeploymentMethod.GITHUB);
      d.setWorkflowRunId(WORKFLOW_RUN_ID);
      User creator = new User();
      creator.setLogin(CREATOR);
      d.setCreator(creator);
      GitRepository repo = mock(GitRepository.class);
      when(repo.getNameWithOwner()).thenReturn(REPO);
      when(repo.getRepositoryId()).thenReturn(880304517L);
      Environment env = mock(Environment.class);
      when(env.getId()).thenReturn(ENV_ID);
      when(env.getName()).thenReturn("production");
      when(env.getRepository()).thenReturn(repo);
      d.setEnvironment(env);
      return d;
    }
  }
}
