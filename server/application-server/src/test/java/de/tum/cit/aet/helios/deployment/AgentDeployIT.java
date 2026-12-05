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

import de.tum.cit.aet.helios.HeliosIntegrationTest;
import de.tum.cit.aet.helios.agent.AgentService;
import de.tum.cit.aet.helios.auth.AuthService;
import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.environment.EnvironmentService;
import de.tum.cit.aet.helios.filters.RepositoryContext;
import de.tum.cit.aet.helios.user.UserRepository;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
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
    RepositoryContext.setRepositoryId(String.valueOf(REPO));
    try {
      deploymentService.deployToEnvironment(new DeployRequest(environmentId, "main", sha));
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

  private long insertStale(long environmentId, String status, OffsetDateTime at) {
    return jdbc.queryForObject(
        "INSERT INTO helios_deployment (environment_id, triggering_user, status, "
            + "status_updated_at, created_at, updated_at, sha, branch_name) "
            + "VALUES (?, 'u', ?, ?, ?, ?, ?, 'main') RETURNING id",
        Long.class,
        environmentId,
        status,
        at,
        at,
        at,
        SHA);
  }
}
