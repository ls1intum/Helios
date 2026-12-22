package de.tum.cit.aet.helios.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.tum.cit.aet.helios.HeliosIntegrationTest;
import de.tum.cit.aet.helios.agent.AgentService;
import de.tum.cit.aet.helios.auth.AuthService;
import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentDto;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.environment.EnvironmentService;
import de.tum.cit.aet.helios.filters.RepositoryContext;
import de.tum.cit.aet.helios.nats.NatsNotificationPublisherService;
import de.tum.cit.aet.helios.notification.email.DeploymentApprovalRequestPayload;
import de.tum.cit.aet.helios.user.UserRepository;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class AgentDeployIT extends HeliosIntegrationTest {

  private static final long REPO = 1L;
  private static final long USER_ID = 77L;
  private static final long AGENT_ENV = 11L;
  private static final long NO_AGENT_ENV = 12L;
  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

  @Autowired private AgentService agentService;
  @Autowired private DeploymentService deploymentService;
  @Autowired private UserRepository userRepository;
  @Autowired private EnvironmentRepository environmentRepository;
  @Autowired private EnvironmentService environmentService;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private TransactionTemplate transactionTemplate;
  @MockitoBean private AuthService authService;
  @MockitoBean private NatsNotificationPublisherService notificationPublisher;

  private JdbcTemplate jdbc;
  private String agentToken;

  @BeforeEach
  void seed() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("TRUNCATE TABLE repository CASCADE");
    jdbc.execute("TRUNCATE TABLE agent CASCADE");
    jdbc.execute("TRUNCATE TABLE public.\"user\" CASCADE");
    jdbc.update(
        "INSERT INTO repository (repository_id, has_issues, has_projects, has_wiki, is_archived, "
            + "is_disabled, is_private, stargazers_count, watchers_count, name_with_owner) "
            + "VALUES (?, false, false, false, false, false, false, 0, 0, ?)",
        REPO,
        "ls1intum/repo");
    jdbc.update(
        "INSERT INTO public.\"user\" (id, login, name, avatar_url, followers, following, "
            + "has_logged_in, notifications_enabled) VALUES (?, 'octocat', 'Octo Cat', 'x', "
            + "0, 0, true, false)",
        USER_ID);
    insertEnv(AGENT_ENV, "agent-env", "AGENT");
    insertEnv(NO_AGENT_ENV, "no-agent-env", "AGENT");
    jdbc.update(
        "INSERT INTO repository_settings (repository_id, playbook_repository, playbook_branch, "
            + "playbook_path) VALUES (?, 'ls1intum/artemis-ansible', 'main', 'default.yml')",
        REPO);

    RepositoryContext.setRepositoryId(String.valueOf(REPO));
    try {
      String enrollment = agentService.create("runner", Set.of(AGENT_ENV)).enrollmentToken();
      agentToken = agentService.register(enrollment).orElseThrow().agentToken();
    } finally {
      RepositoryContext.clear();
    }

    when(authService.hasRole(anyString())).thenReturn(true);
    when(authService.getUserId()).thenReturn("keycloak-subject");
    when(authService.getPreferredUsername()).thenReturn("octocat");
    when(authService.getUserFromGithubId())
        .thenAnswer(i -> userRepository.findById(USER_ID).orElseThrow());
  }

  private void insertEnv(long id, String name, String method) {
    jdbc.update(
        "INSERT INTO environment (id, repository_id, name, enabled, locked, type, "
            + "deployment_method, version) VALUES (?, ?, ?, true, false, 'STAGING', ?, 0)",
        id,
        REPO,
        name,
        method);
  }

  private void deploy(long environmentId, String sha) {
    deploy(environmentId, "main", sha);
  }

  private void deploy(long environmentId, String branch, String sha) {
    RepositoryContext.setRepositoryId(String.valueOf(REPO));
    try {
      deploymentService.deployToEnvironment(new DeployRequest(environmentId, branch, sha));
    } finally {
      RepositoryContext.clear();
    }
  }

  private long onlyDeploymentId(long environmentId) {
    return jdbc.queryForObject(
        "SELECT id FROM helios_deployment WHERE environment_id = ?", Long.class, environmentId);
  }

  private String statusOf(long id) {
    return jdbc.queryForObject(
        "SELECT status FROM helios_deployment WHERE id = ?", String.class, id);
  }

  @Test
  void deploy_poll_status_endsAsSuccessInHistory() throws Exception {
    deploy(AGENT_ENV, SHA);
    long id = onlyDeploymentId(AGENT_ENV);
    assertThat(statusOf(id)).isEqualTo("QUEUED");

    mockMvc
        .perform(post("/api/agent/poll").header("Authorization", "Bearer " + agentToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.jobId", is((int) id)))
        .andExpect(jsonPath("$.commitSha", is(SHA)))
        // the requester's login, not the identity provider's subject id
        .andExpect(jsonPath("$.requestedBy", is("octocat")));
    assertThat(statusOf(id)).isEqualTo("IN_PROGRESS");

    mockMvc
        .perform(
            post("/api/agent/jobs/{id}/status", id)
                .header("Authorization", "Bearer " + agentToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"DEPLOYMENT_SUCCESS\"}"))
        .andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("DEPLOYMENT_SUCCESS");

    mockMvc
        .perform(
            get("/api/deployments/environment/{id}/activity-history", AGENT_ENV)
                .header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id", is((int) id)))
        .andExpect(jsonPath("$[0].state", is("SUCCESS")));
  }

  @Test
  void deploy_withoutAssignedAgent_isRefusedBeforeAnyRowIsWritten() {
    assertThatThrownBy(() -> deploy(NO_AGENT_ENV, SHA))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    assertThat(
            jdbc.queryForObject("SELECT count(*) FROM helios_deployment", Integer.class))
        .isZero();
  }

  @Test
  void deploy_malformedSha_isRefusedBeforeAnyRowIsWritten() {
    assertThatThrownBy(() -> deploy(AGENT_ENV, "main"))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode().value()).isEqualTo(400));
    assertThat(
            jdbc.queryForObject("SELECT count(*) FROM helios_deployment", Integer.class))
        .isZero();
  }

  @Test
  void shouldRejectDeployWithoutPlaybook() {
    jdbc.update("DELETE FROM repository_settings");
    // a TEST environment is locked by a deploy, so a rejection must leave it unlocked
    jdbc.update("UPDATE environment SET type = 'TEST' WHERE id = ?", AGENT_ENV);

    assertThatThrownBy(() -> deploy(AGENT_ENV, SHA))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> {
              assertThat(e.getStatusCode().value()).isEqualTo(409);
              assertThat(e.getReason())
                  .isEqualTo(
                      "No Ansible playbook is configured for this environment. Set one in "
                          + "Setup Helios Runner or on the environment.");
            });
    assertThat(
            jdbc.queryForObject("SELECT count(*) FROM helios_deployment", Integer.class))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT locked FROM environment WHERE id = ?", Boolean.class, AGENT_ENV))
        .isFalse();
  }

  @Test
  void shouldSnapshotEffectivePlaybookOnDeployment() throws Exception {
    deploy(AGENT_ENV, SHA);
    long id = onlyDeploymentId(AGENT_ENV);
    // the project default changes while the job is queued
    jdbc.update(
        "UPDATE repository_settings SET playbook_repository = 'ls1intum/other', "
            + "playbook_branch = 'feature/x', playbook_path = 'other.yml'");

    assertThat(
            jdbc.queryForMap(
                "SELECT playbook_repository, playbook_branch, playbook_path "
                    + "FROM helios_deployment WHERE id = ?",
                id))
        .containsEntry("playbook_repository", "ls1intum/artemis-ansible")
        .containsEntry("playbook_branch", "main")
        .containsEntry("playbook_path", "default.yml");
    mockMvc
        .perform(post("/api/agent/poll").header("Authorization", "Bearer " + agentToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.playbookRepository", is("ls1intum/artemis-ansible")))
        .andExpect(jsonPath("$.playbookBranch", is("main")))
        .andExpect(jsonPath("$.playbookPath", is("default.yml")));
  }

  @Test
  void staleAgentJobs_blockNewDeploys_andAreNeverModified() {
    OffsetDateTime stale = OffsetDateTime.now().minusHours(3);
    for (String status : List.of("QUEUED", "WAITING", "IN_PROGRESS")) {
      jdbc.update("DELETE FROM helios_deployment");
      long id = insertStale(AGENT_ENV, status, stale);

      assertThatThrownBy(() -> deploy(AGENT_ENV, SHA)).isInstanceOf(DeploymentException.class);

      assertThat(statusOf(id)).isEqualTo(status);
      assertThat(
              jdbc.queryForObject("SELECT count(*) FROM helios_deployment", Integer.class))
          .isEqualTo(1);
      Environment env = environmentRepository.findById(AGENT_ENV).orElseThrow();
      assertThatThrownBy(
              () ->
                  ReflectionTestUtils.invokeMethod(
                      environmentService, "validateNoBlockingActiveDeployment", env))
          .isInstanceOf(DeploymentException.class);
      assertThat(statusOf(id)).isEqualTo(status);
    }
  }

  /** A deployment marked with the environment's current method. */
  private long insertStale(long environmentId, String status, OffsetDateTime at) {
    String method =
        jdbc.queryForObject(
            "SELECT deployment_method FROM environment WHERE id = ?", String.class, environmentId);
    return insertStale(environmentId, status, at, method);
  }

  private long insertStale(long environmentId, String status, OffsetDateTime at, String method) {
    return jdbc.queryForObject(
        "INSERT INTO helios_deployment (environment_id, triggering_user, status, "
            + "status_updated_at, created_at, updated_at, sha, branch_name, deployment_method) "
            + "VALUES (?, 'u', ?, ?, ?, ?, ?, 'main', ?) RETURNING id",
        Long.class,
        environmentId,
        status,
        at,
        at,
        at,
        SHA,
        method);
  }

  // ---- row marker, branch recording and method changes ----

  @Test
  void deploy_marksTheRowAgent_andRecordsTheRequestedBranch() {
    jdbc.update(
        "UPDATE environment SET deployment_workflow_branch = 'deploy-config' WHERE id = ?",
        AGENT_ENV);
    deploy(AGENT_ENV, "feature/x", SHA);
    long id = onlyDeploymentId(AGENT_ENV);
    assertThat(
            jdbc.queryForMap(
                "SELECT deployment_method, branch_name, source_branch_name "
                    + "FROM helios_deployment WHERE id = ?",
                id))
        .containsEntry("deployment_method", "AGENT")
        .containsEntry("branch_name", "feature/x")
        .containsEntry("source_branch_name", "feature/x");
  }

  @Test
  void githubDeploymentMarkedUnknownByTheUpgrade_blocksNeitherDeployNorUnlock() {
    // V64 marks a GitHub deployment that was still active at the upgrade UNKNOWN.
    insertStale(AGENT_ENV, "UNKNOWN", OffsetDateTime.now().minusMinutes(1), "GITHUB");
    Environment env = environmentRepository.findById(AGENT_ENV).orElseThrow();

    ReflectionTestUtils.invokeMethod(
        environmentService, "validateNoBlockingActiveDeployment", env);
    deploy(AGENT_ENV, SHA);

    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM helios_deployment WHERE environment_id = ? "
                    + "AND deployment_method = 'AGENT'",
                String.class,
                AGENT_ENV))
        .isEqualTo("QUEUED");
  }

  @Test
  void updatingAnEnvironment_ignoresTheDeploymentMethod() throws Exception {
    deploy(AGENT_ENV, SHA);

    // An active deployment no longer blocks saving the settings, and the method stays AGENT.
    updateEnvironment(AGENT_ENV, "GITHUB");

    assertThat(environmentRepository.findById(AGENT_ENV).orElseThrow().getDeploymentMethod())
        .isEqualTo(Environment.DeploymentMethod.AGENT);
  }

  @Test
  void deploy_waitsForTheEnvironmentRowLock() throws Exception {
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      final Future<?> holder =
          pool.submit(
              () ->
                  transactionTemplate.executeWithoutResult(
                      tx -> {
                        environmentRepository.lockById(AGENT_ENV).orElseThrow();
                        locked.countDown();
                        await(release);
                      }));
      assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
      final Future<?> deployment = pool.submit(() -> deploy(AGENT_ENV, SHA));
      Thread.sleep(500);
      assertThat(deployment.isDone()).isFalse();

      release.countDown();
      holder.get(10, TimeUnit.SECONDS);
      deployment.get(10, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
    assertThat(statusOf(onlyDeploymentId(AGENT_ENV))).isEqualTo("QUEUED");
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /** Saves the environment settings with the given (ignored) {@code deploymentMethod}. */
  private void updateEnvironment(long environmentId, String method) throws Exception {
    EnvironmentDto dto =
        objectMapper.readValue(
            "{\"id\":" + environmentId + ",\"name\":\"agent-env\",\"enabled\":true,"
                + "\"type\":\"STAGING\",\"deploymentMethod\":\"" + method + "\"}",
            EnvironmentDto.class);
    RepositoryContext.setRepositoryId(String.valueOf(REPO));
    try {
      environmentService.updateEnvironment(environmentId, dto);
    } finally {
      RepositoryContext.clear();
    }
  }

  // ---- approval email ----

  @Test
  void deploy_withRequiredReviewers_emailsEachReviewerWithAUserRowAfterCommit() {
    jdbc.update(
        "INSERT INTO public.\"user\" (id, login, name, avatar_url, followers, following, "
            + "has_logged_in, notifications_enabled) VALUES (78, 'alice', 'Alice', 'x', "
            + "0, 0, true, true)");
    jdbc.update(
        "INSERT INTO environment_protection_rule (id, environment_id, rule_type, "
            + "prevent_self_review, reviewers) VALUES (1, ?, 'REQUIRED_REVIEWERS', false, "
            + "?::jsonb)",
        AGENT_ENV,
        "[{\"type\":\"User\",\"reviewer\":{\"login\":\"alice\"}},"
            + "{\"type\":\"User\",\"reviewer\":{\"login\":\"ghost\"}}]");

    deploy(AGENT_ENV, "feat/x", SHA);

    long id = onlyDeploymentId(AGENT_ENV);
    assertThat(statusOf(id)).isEqualTo("WAITING");
    verify(notificationPublisher)
        .send(
            argThat(user -> "alice".equals(user.getLogin())),
            eq(
                new DeploymentApprovalRequestPayload(
                    "alice",
                    "agent-env",
                    "ls1intum/repo",
                    String.valueOf(REPO),
                    String.valueOf(id),
                    "octocat",
                    "feat/x",
                    SHA)));
    verify(notificationPublisher).send(any(), any());
    assertThat(
            jdbc.queryForObject(
                "SELECT email_sent_at IS NOT NULL FROM deployment_approval_request "
                    + "WHERE reviewer_login = 'alice'",
                Boolean.class))
        .isTrue();
    // no user row: no address to send to
    assertThat(
            jdbc.queryForObject(
                "SELECT email_sent_at IS NULL FROM deployment_approval_request "
                    + "WHERE reviewer_login = 'ghost'",
                Boolean.class))
        .isTrue();
  }

  @Test
  void deploy_withoutRequiredReviewers_emailsNobody() {
    deploy(AGENT_ENV, SHA);

    assertThat(statusOf(onlyDeploymentId(AGENT_ENV))).isEqualTo("QUEUED");
    verify(notificationPublisher, never()).send(any(), any());
  }
}
