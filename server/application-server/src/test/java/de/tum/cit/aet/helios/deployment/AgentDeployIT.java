package de.tum.cit.aet.helios.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
import de.tum.cit.aet.helios.user.UserRepository;
import de.tum.cit.aet.helios.workflow.github.GitHubWorkflowRunSyncService;
import java.net.URI;
import java.net.URL;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHWorkflowRun;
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
  private static final long GITHUB_ENV = 13L;
  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

  @Autowired private AgentService agentService;
  @Autowired private DeploymentService deploymentService;
  @Autowired private OrphanHeliosDeploymentRecoveryService recoveryService;
  @Autowired private UserRepository userRepository;
  @Autowired private EnvironmentRepository environmentRepository;
  @Autowired private EnvironmentService environmentService;
  @Autowired private GitHubWorkflowRunSyncService workflowRunSyncService;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private TransactionTemplate transactionTemplate;
  @MockitoBean private AuthService authService;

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
    insertEnv(GITHUB_ENV, "github-env", "GITHUB");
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
    verify(gitHubService, never()).dispatchWorkflow(anyString(), anyString(), anyString(), any());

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
  void sweeper_ignoresAgentMethodDeployments() {
    OffsetDateTime old = OffsetDateTime.now().minusHours(3);
    final long agentQueued = insertStale(AGENT_ENV, "QUEUED", old);
    final long agentWaiting = insertStale(AGENT_ENV, "WAITING", old);
    final long githubWaiting = insertStale(GITHUB_ENV, "WAITING", old);
    recoveryService.markStuckOrphanHeliosDeploymentsAsFailure();

    assertThat(List.of(statusOf(agentQueued), statusOf(agentWaiting), statusOf(githubWaiting)))
        .containsExactly("QUEUED", "WAITING", "FAILED");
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

  @Test
  void staleGithubJob_isStillAgedOutToUnknown() {
    long id = insertStale(GITHUB_ENV, "WAITING", OffsetDateTime.now().minusHours(3));
    Environment env = environmentRepository.findById(GITHUB_ENV).orElseThrow();

    Boolean canRedeploy =
        ReflectionTestUtils.invokeMethod(deploymentService, "canRedeploy", env, 20L);

    assertThat(canRedeploy).isTrue();
    assertThat(statusOf(id)).isEqualTo("UNKNOWN");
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
  void sweeperAndRedeployGuard_followTheRowMarker_notTheEnvironmentsCurrentMethod() {
    OffsetDateTime old = OffsetDateTime.now().minusHours(3);
    // left over from before each environment switched its method
    final long githubRowInAgentEnv = insertStale(AGENT_ENV, "WAITING", old, "GITHUB");
    final long agentRowInGithubEnv = insertStale(GITHUB_ENV, "IN_PROGRESS", old, "AGENT");

    recoveryService.markStuckOrphanHeliosDeploymentsAsFailure();

    assertThat(statusOf(githubRowInAgentEnv)).isEqualTo("FAILED");
    assertThat(statusOf(agentRowInGithubEnv)).isEqualTo("IN_PROGRESS");
    Environment githubEnv = environmentRepository.findById(GITHUB_ENV).orElseThrow();
    Boolean canRedeploy =
        ReflectionTestUtils.invokeMethod(deploymentService, "canRedeploy", githubEnv, 20L);
    assertThat(canRedeploy).isFalse();
    assertThat(statusOf(agentRowInGithubEnv)).isEqualTo("IN_PROGRESS");
  }

  @Test
  void workflowRunOnTheSameBranch_doesNotTouchAnAgentRow() {
    jdbc.update(
        "INSERT INTO workflow (id, repository_id, state, label, name) "
            + "VALUES (51, ?, 'ACTIVE', 'NONE', 'Deploy')",
        REPO);
    jdbc.update("UPDATE environment SET deployment_workflow_id = 51 WHERE id = ?", GITHUB_ENV);
    final long githubRow =
        insertStale(GITHUB_ENV, "WAITING", OffsetDateTime.now().minusMinutes(10));
    final long agentRow =
        insertStale(AGENT_ENV, "DEPLOYMENT_SUCCESS", OffsetDateTime.now().minusMinutes(5));

    ReflectionTestUtils.invokeMethod(
        workflowRunSyncService, "processRunForHeliosDeployment", queuedDeployRun(9_100L, 51L));

    assertThat(statusOf(agentRow)).isEqualTo("DEPLOYMENT_SUCCESS");
    assertThat(
            jdbc.queryForObject(
                "SELECT workflow_run_id FROM helios_deployment WHERE id = ?", Long.class, agentRow))
        .isNull();
    assertThat(statusOf(githubRow)).isEqualTo("QUEUED");
    assertThat(
            jdbc.queryForObject(
                "SELECT workflow_run_id FROM helios_deployment WHERE id = ?",
                Long.class,
                githubRow))
        .isEqualTo(9_100L);
  }

  @Test
  void changingTheDeploymentMethod_isRefusedWhileDeploymentIsActive() throws Exception {
    deploy(AGENT_ENV, SHA);
    final long id = onlyDeploymentId(AGENT_ENV);

    assertThatThrownBy(() -> updateMethod(AGENT_ENV, "GITHUB"))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    assertThat(environmentRepository.findById(AGENT_ENV).orElseThrow().getDeploymentMethod())
        .isEqualTo(Environment.DeploymentMethod.AGENT);
    // saving other settings with the unchanged method is still possible
    updateMethod(AGENT_ENV, "AGENT");

    jdbc.update("UPDATE helios_deployment SET status = 'CANCELLED' WHERE id = ?", id);
    updateMethod(AGENT_ENV, "GITHUB");
    assertThat(environmentRepository.findById(AGENT_ENV).orElseThrow().getDeploymentMethod())
        .isEqualTo(Environment.DeploymentMethod.GITHUB);
  }

  @Test
  void deployWhileTheMethodChanges_waitsForTheChangeAndIsRefused() throws Exception {
    CountDownLatch changed = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      // The method change is saved but not yet committed while the deploy runs.
      final Future<?> change =
          pool.submit(
              () -> {
                updateMethodInTransaction(
                    AGENT_ENV,
                    "GITHUB",
                    () -> {
                      changed.countDown();
                      await(commit);
                    });
                return null;
              });
      assertThat(changed.await(10, TimeUnit.SECONDS)).isTrue();
      final Future<?> deployment = pool.submit(() -> deploy(AGENT_ENV, SHA));
      Thread.sleep(500);
      commit.countDown();
      change.get(10, TimeUnit.SECONDS);

      assertThatThrownBy(() -> deployment.get(10, TimeUnit.SECONDS))
          .hasCauseInstanceOf(ResponseStatusException.class);
    } finally {
      commit.countDown();
      pool.shutdownNow();
    }
    assertThat(environmentRepository.findById(AGENT_ENV).orElseThrow().getDeploymentMethod())
        .isEqualTo(Environment.DeploymentMethod.GITHUB);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM helios_deployment WHERE environment_id = ?",
                Long.class,
                AGENT_ENV))
        .isZero();
  }

  @Test
  void deployWhenTheMethodChangesAfterValidation_isRefusedAndLeavesNoLock() {
    final long testEnv = 14L;
    jdbc.update(
        "INSERT INTO environment (id, repository_id, name, enabled, locked, type, "
            + "deployment_method, version) VALUES (?, ?, 'test-env', true, false, 'TEST', "
            + "'AGENT', 0)",
        testEnv,
        REPO);
    RepositoryContext.setRepositoryId(String.valueOf(REPO));
    try {
      agentService.create("test-runner", Set.of(testEnv));
    } finally {
      RepositoryContext.clear();
    }
    // The permission check runs after the environment was loaded: switch the method right then.
    AtomicBoolean switched = new AtomicBoolean();
    when(authService.hasRole(anyString()))
        .thenAnswer(
            i -> {
              if (switched.compareAndSet(false, true)) {
                jdbc.update(
                    "UPDATE environment SET deployment_method = 'GITHUB' WHERE id = ?", testEnv);
              }
              return true;
            });

    assertThatThrownBy(() -> deploy(testEnv, SHA))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM helios_deployment WHERE environment_id = ?",
                Long.class,
                testEnv))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT locked FROM environment WHERE id = ?", Boolean.class, testEnv))
        .isFalse();
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private void updateMethod(long environmentId, String method) throws Exception {
    updateMethodInTransaction(environmentId, method, () -> {});
  }

  /** Changes the method and runs {@code beforeCommit} inside the same transaction. */
  private void updateMethodInTransaction(long environmentId, String method, Runnable beforeCommit)
      throws Exception {
    EnvironmentDto dto =
        objectMapper.readValue(
            "{\"id\":" + environmentId + ",\"name\":\"agent-env\",\"enabled\":true,"
                + "\"type\":\"STAGING\",\"deploymentMethod\":\"" + method + "\"}",
            EnvironmentDto.class);
    RepositoryContext.setRepositoryId(String.valueOf(REPO));
    try {
      transactionTemplate.executeWithoutResult(
          tx -> {
            environmentService.updateEnvironment(environmentId, dto);
            environmentRepository.flush();
            beforeCommit.run();
          });
    } finally {
      RepositoryContext.clear();
    }
  }

  /**
   * A queued run of the deployment workflow on branch main. Subclassed instead of mocked because
   * {@code getId()} is a bridge-method-injected accessor that Mockito cannot stub.
   */
  private static GHWorkflowRun queuedDeployRun(long runId, long workflowId) {
    Date now = new Date();
    GHRepository repository =
        new GHRepository() {
          @Override
          public long getId() {
            return REPO;
          }
        };
    return new GHWorkflowRun() {
      @Override
      public long getId() {
        return runId;
      }

      @Override
      public GHRepository getRepository() {
        return repository;
      }

      @Override
      public long getWorkflowId() {
        return workflowId;
      }

      @Override
      public String getHeadBranch() {
        return "main";
      }

      @Override
      public Date getRunStartedAt() {
        return now;
      }

      @Override
      public Date getUpdatedAt() {
        return now;
      }

      @Override
      public Status getStatus() {
        return Status.QUEUED;
      }

      @Override
      public Conclusion getConclusion() {
        return null;
      }

      @Override
      public URL getHtmlUrl() {
        try {
          return URI.create("https://github.com/ls1intum/repo/actions/runs/" + runId).toURL();
        } catch (java.net.MalformedURLException e) {
          throw new IllegalStateException(e);
        }
      }
    };
  }
}
