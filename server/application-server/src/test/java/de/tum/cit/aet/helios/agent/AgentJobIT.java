package de.tum.cit.aet.helios.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.tum.cit.aet.helios.HeliosIntegrationTest;
import de.tum.cit.aet.helios.agent.dto.JobDto;
import de.tum.cit.aet.helios.deployment.DeploymentException;
import de.tum.cit.aet.helios.deployment.DeploymentService;
import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.environment.EnvironmentService;
import de.tum.cit.aet.helios.filters.RepositoryContext;
import de.tum.cit.aet.helios.nats.NatsNotificationPublisherService;
import de.tum.cit.aet.helios.notification.email.DeploymentFailurePayload;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.ResultActions;

class AgentJobIT extends HeliosIntegrationTest {

  private static final long REPO = 1L;
  private static final long ENV_1 = 11L;
  private static final long ENV_2 = 12L;
  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
  private static final int CAP = 5 * 1024 * 1024;
  private static final long CREATOR_ID = 77L;

  @Autowired private AgentService agentService;
  @Autowired private AgentRepository agentRepository;
  @Autowired private AgentJobService jobService;
  @Autowired private AgentJobTimeoutService timeoutService;
  @Autowired private DeploymentService deploymentService;
  @Autowired private EnvironmentService environmentService;
  @Autowired private EnvironmentRepository environmentRepository;
  @MockitoBean private NatsNotificationPublisherService notificationPublisher;

  private JdbcTemplate jdbc;
  private Agent agent1;
  private String token1;
  private String token2;

  @BeforeEach
  void seed() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("TRUNCATE TABLE repository CASCADE");
    jdbc.execute("TRUNCATE TABLE agent CASCADE");
    jdbc.execute("TRUNCATE TABLE public.\"user\" CASCADE");
    jdbc.update(
        "INSERT INTO public.\"user\" (id, login, name, avatar_url, followers, following, "
            + "has_logged_in, notifications_enabled) VALUES (?, 'octocat', 'Octo Cat', 'x', "
            + "0, 0, true, true)",
        CREATOR_ID);
    jdbc.update(
        "INSERT INTO repository (repository_id, has_issues, has_projects, has_wiki, is_archived, "
            + "is_disabled, is_private, stargazers_count, watchers_count, name_with_owner) "
            + "VALUES (?, false, false, false, false, false, false, 0, 0, ?)",
        REPO,
        "ls1intum/repo");
    insertEnv(ENV_1, "env-1");
    insertEnv(ENV_2, "env-2");
    token1 = newAgent("runner-1", ENV_1);
    token2 = newAgent("runner-2", ENV_2);
    agent1 = agentRepository.findAll().stream()
        .filter(a -> a.getName().equals("runner-1"))
        .findFirst()
        .orElseThrow();
  }

  private void insertEnv(long id, String name) {
    jdbc.update(
        "INSERT INTO environment (id, repository_id, name, enabled, locked, deployment_method, "
            + "version) VALUES (?, ?, ?, true, false, 'AGENT', 0)",
        id,
        REPO,
        name);
  }

  /** Creates and enrolls an agent; returns its token. */
  private String newAgent(String name, long environmentId) {
    RepositoryContext.setRepositoryId(String.valueOf(REPO));
    try {
      String enrollment = agentService.create(name, Set.of(environmentId)).enrollmentToken();
      return agentService.register(enrollment).orElseThrow().agentToken();
    } finally {
      RepositoryContext.clear();
    }
  }

  private long insertDeployment(long environmentId, String status) {
    return insertDeployment(environmentId, status, OffsetDateTime.now());
  }

  private long insertDeployment(long environmentId, String status, OffsetDateTime createdAt) {
    return insertDeployment(environmentId, status, createdAt, "AGENT");
  }

  private long insertDeployment(
      long environmentId, String status, OffsetDateTime createdAt, String method) {
    return jdbc.queryForObject(
        "INSERT INTO helios_deployment (environment_id, triggering_user, status, "
            + "status_updated_at, created_at, updated_at, sha, branch_name, deployment_method) "
            + "VALUES (?, 'user-1', ?, ?, ?, ?, ?, 'main', ?) RETURNING id",
        Long.class,
        environmentId,
        status,
        createdAt,
        createdAt,
        createdAt,
        SHA,
        method);
  }

  private List<String> logOf(long id) {
    return jdbc.queryForList(
        "SELECT text FROM deployment_log_chunk WHERE deployment_id = ? ORDER BY seq",
        String.class,
        id);
  }

  /** An IN_PROGRESS job already claimed by agent 1. */
  private long runningJob() {
    long id = insertDeployment(ENV_1, "IN_PROGRESS");
    jdbc.update("UPDATE helios_deployment SET agent_id = ? WHERE id = ?", agent1.getId(), id);
    return id;
  }

  /** An IN_PROGRESS job of agent 1 started by the user "octocat". */
  private long runningJobWithCreator() {
    long id = runningJob();
    jdbc.update("UPDATE helios_deployment SET user_id = ? WHERE id = ?", CREATOR_ID, id);
    return id;
  }

  /** Exactly one failure email, to the creator, about env-1 of ls1intum/repo. */
  private void verifyOneFailureEmailToCreator() {
    verify(notificationPublisher)
        .send(
            argThat(user -> "octocat".equals(user.getLogin())),
            argThat(
                payload ->
                    payload instanceof DeploymentFailurePayload failure
                        && failure.username().equals("octocat")
                        && failure.environment().equals("env-1")
                        && failure.sourceBranch().equals("main")
                        && failure.repositoryId().equals(String.valueOf(REPO))
                        && failure.repositoryName().equals("ls1intum/repo")));
  }

  private String statusOf(long id) {
    return jdbc.queryForObject(
        "SELECT status FROM helios_deployment WHERE id = ?", String.class, id);
  }

  private ResultActions poll(String token) throws Exception {
    return mockMvc.perform(post("/api/agent/poll").header("Authorization", "Bearer " + token));
  }

  private ResultActions reportStatus(String token, long id, String status) throws Exception {
    return mockMvc.perform(
        post("/api/agent/jobs/{id}/status", id)
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"" + status + "\"}"));
  }

  private ResultActions log(String token, long id, String linesJson) throws Exception {
    return mockMvc.perform(
        post("/api/agent/jobs/{id}/log", id)
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"lines\":" + linesJson + "}"));
  }

  // ---- claim ----

  @Test
  void poll_withoutRepositoryHeader_claimsQueuedJob() throws Exception {
    long id = insertDeployment(ENV_1, "QUEUED");
    poll(token1)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.jobId", is((int) id)))
        .andExpect(jsonPath("$.environmentName", is("env-1")))
        .andExpect(jsonPath("$.commitSha", is(SHA)))
        .andExpect(jsonPath("$.requestedBy", is("unknown")));
    assertThat(statusOf(id)).isEqualTo("IN_PROGRESS");
    assertThat(
            jdbc.queryForObject(
                "SELECT agent_id FROM helios_deployment WHERE id = ?", Long.class, id))
        .isEqualTo(agent1.getId());
    poll(token1).andExpect(status().isNoContent());
  }

  @Test
  void poll_returnsPlaybookLocationOfTheDeployment() throws Exception {
    long id = insertDeployment(ENV_1, "QUEUED");
    jdbc.update(
        "UPDATE helios_deployment SET playbook_repository = 'ls1intum/artemis-ansible', "
            + "playbook_branch = 'feature/helios-runner-wrappers', "
            + "playbook_path = 'playbooks/helios-runner/artemis-tests-deploy.yml' WHERE id = ?",
        id);
    poll(token1)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.jobId", is((int) id)))
        .andExpect(jsonPath("$.playbookRepository", is("ls1intum/artemis-ansible")))
        .andExpect(jsonPath("$.playbookBranch", is("feature/helios-runner-wrappers")))
        .andExpect(
            jsonPath("$.playbookPath", is("playbooks/helios-runner/artemis-tests-deploy.yml")));
  }

  @Test
  void poll_withoutPlaybookSnapshot_sendsNullLocation() throws Exception {
    insertDeployment(ENV_1, "QUEUED");
    poll(token1)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.playbookRepository", nullValue()))
        .andExpect(jsonPath("$.playbookBranch", nullValue()))
        .andExpect(jsonPath("$.playbookPath", nullValue()));
  }

  @Test
  void claim_isExclusiveUnderConcurrency() throws Exception {
    insertDeployment(ENV_1, "QUEUED");
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch start = new CountDownLatch(1);
      Callable<Optional<JobDto>> task =
          () -> {
            start.await();
            return jobService.claimNext(agentRepository.findById(agent1.getId()).orElseThrow());
          };
      Future<Optional<JobDto>> a = pool.submit(task);
      Future<Optional<JobDto>> b = pool.submit(task);
      start.countDown();
      long claimed = List.of(a.get(), b.get()).stream().filter(Optional::isPresent).count();
      assertThat(claimed).isEqualTo(1);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void claim_onlyOwnEnvironments() throws Exception {
    long foreign = insertDeployment(ENV_2, "QUEUED");
    poll(token1).andExpect(status().isNoContent());
    assertThat(statusOf(foreign)).isEqualTo("QUEUED");
  }

  @Test
  void claim_skipsWaitingApproval() throws Exception {
    long waiting = insertDeployment(ENV_1, "WAITING");
    poll(token1).andExpect(status().isNoContent());
    assertThat(statusOf(waiting)).isEqualTo("WAITING");
  }

  @Test
  void claim_takesOldestFirst() throws Exception {
    long newer = insertDeployment(ENV_1, "QUEUED", OffsetDateTime.now().minusMinutes(1));
    long older = insertDeployment(ENV_1, "QUEUED", OffsetDateTime.now().minusMinutes(5));
    poll(token1).andExpect(jsonPath("$.jobId", is((int) older)));
    assertThat(statusOf(newer)).isEqualTo("QUEUED");
  }

  // ---- status ----

  @Test
  void status_foreignJob_returns404() throws Exception {
    long id = runningJob();
    reportStatus(token2, id, "DEPLOYMENT_SUCCESS").andExpect(status().isNotFound());
    reportStatus(token1, 999999L, "DEPLOYMENT_SUCCESS").andExpect(status().isNotFound());
    assertThat(statusOf(id)).isEqualTo("IN_PROGRESS");
  }

  @Test
  void status_invalidValue_returns400() throws Exception {
    long id = runningJob();
    reportStatus(token1, id, "WAITING").andExpect(status().isBadRequest());
    reportStatus(token1, id, "IN_PROGRESS").andExpect(status().isBadRequest());
    reportStatus(token1, id, "bogus").andExpect(status().isBadRequest());
    assertThat(statusOf(id)).isEqualTo("IN_PROGRESS");
  }

  @Test
  void status_success_marksEnvironmentDeployed() throws Exception {
    long id = runningJob();
    reportStatus(token1, id, "DEPLOYMENT_SUCCESS")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelRequested", is(false)));
    assertThat(statusOf(id)).isEqualTo("DEPLOYMENT_SUCCESS");
    Environment env = environmentRepository.findById(ENV_1).orElseThrow();
    assertThat(env.getDeployedAt()).isNotNull();
    assertThat(env.getStatusChangedAt()).isNotNull();
  }

  @Test
  void status_duplicateTerminal_isIdempotent() throws Exception {
    long id = runningJob();
    reportStatus(token1, id, "FAILED").andExpect(status().isOk());
    OffsetDateTime first =
        jdbc.queryForObject(
            "SELECT status_updated_at FROM helios_deployment WHERE id = ?",
            OffsetDateTime.class,
            id);
    reportStatus(token1, id, "FAILED").andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("FAILED");
    assertThat(
            jdbc.queryForObject(
                "SELECT status_updated_at FROM helios_deployment WHERE id = ?",
                OffsetDateTime.class,
                id))
        .isEqualTo(first);
  }

  @Test
  void status_conflictingTerminal_returns409() throws Exception {
    long id = runningJob();
    reportStatus(token1, id, "FAILED").andExpect(status().isOk());
    reportStatus(token1, id, "DEPLOYMENT_SUCCESS").andExpect(status().isConflict());
    assertThat(statusOf(id)).isEqualTo("FAILED");
  }

  // ---- log ----

  @Test
  void log_appendsChunksInOrder() throws Exception {
    long id = runningJob();
    log(token1, id, "[\"one\",\"two\"]").andExpect(status().isOk());
    log(token1, id, "[\"three\"]").andExpect(status().isOk());
    List<String> texts =
        jdbc.queryForList(
            "SELECT text FROM deployment_log_chunk WHERE deployment_id = ? ORDER BY seq",
            String.class,
            id);
    assertThat(String.join("\n", texts)).isEqualTo("one\ntwo\nthree");
  }

  @Test
  void log_foreignJob_returns404() throws Exception {
    long id = runningJob();
    log(token2, id, "[\"x\"]").andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_log_chunk", Long.class))
        .isZero();
  }

  @Test
  void log_oversizedRequest_returns413() throws Exception {
    long id = runningJob();
    String big = "\"" + "x".repeat(64 * 1024 + 1) + "\"";
    log(token1, id, "[" + big + "]").andExpect(status().isPayloadTooLarge());
    assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_log_chunk", Long.class))
        .isZero();
  }

  @Test
  void log_maxSizedRequest_isAccepted() throws Exception {
    long id = runningJob();
    String ok = "\"" + "x".repeat(64 * 1024) + "\"";
    log(token1, id, "[" + ok + "]").andExpect(status().isOk());
  }

  @Test
  void log_totalCapTruncatesWithMarker() throws Exception {
    long id = runningJob();
    jdbc.update(
        "INSERT INTO deployment_log_chunk (deployment_id, seq, text, created_at) "
            + "VALUES (?, 0, repeat('x', ?), now())",
        id,
        CAP - 10);
    log(token1, id, "[\"" + "y".repeat(100) + "\"]").andExpect(status().isOk());

    List<String> texts =
        jdbc.queryForList(
            "SELECT text FROM deployment_log_chunk WHERE deployment_id = ? ORDER BY seq",
            String.class,
            id);
    assertThat(texts.getLast()).contains("truncated");
    long total = texts.stream().mapToLong(String::length).sum();
    assertThat(total).isLessThan(CAP + 200);
    assertThat(String.join("", texts)).doesNotContain("y".repeat(11));

    int chunks = texts.size();
    log(token1, id, "[\"more\"]").andExpect(status().isOk());
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM deployment_log_chunk WHERE deployment_id = ?",
                Integer.class,
                id))
        .isEqualTo(chunks);
  }

  // ---- cancel flag ----

  @Test
  void cancelFlag_returnedOnLogAndStatus() throws Exception {
    long id = runningJob();
    log(token1, id, "[]").andExpect(jsonPath("$.cancelRequested", is(false)));
    jdbc.update("UPDATE helios_deployment SET cancel_requested = true WHERE id = ?", id);
    log(token1, id, "[\"x\"]").andExpect(jsonPath("$.cancelRequested", is(true)));
    reportStatus(token1, id, "CANCELLED")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelRequested", is(true)));
    assertThat(statusOf(id)).isEqualTo("CANCELLED");
  }

  // ---- progress ----

  @Test
  void phases_setStepTimestampsAndDurations() throws Exception {
    long id = insertDeployment(ENV_1, "QUEUED");
    poll(token1).andExpect(status().isOk());
    assertThat(timestamp(id, "workflow_started_at")).isNotNull();
    assertThat(timestamp(id, "deploy_job_started_at")).isNull();

    log(token1, id, "[\"preparing\"]").andExpect(status().isOk());
    assertThat(timestamp(id, "deploy_job_started_at")).isNull();

    mockMvc
        .perform(
            post("/api/agent/jobs/{id}/log", id)
                .header("Authorization", "Bearer " + token1)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lines\":[],\"phase\":\"RUNNING\"}"))
        .andExpect(status().isOk());
    OffsetDateTime deployStarted = timestamp(id, "deploy_job_started_at");
    assertThat(deployStarted).isNotNull();
    assertThat(durationOf(id, "pre_deploy_duration_seconds")).isNotNull();

    mockMvc
        .perform(
            post("/api/agent/jobs/{id}/log", id)
                .header("Authorization", "Bearer " + token1)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lines\":[],\"phase\":\"RUNNING\"}"))
        .andExpect(status().isOk());
    assertThat(timestamp(id, "deploy_job_started_at")).isEqualTo(deployStarted);

    reportStatus(token1, id, "DEPLOYMENT_SUCCESS").andExpect(status().isOk());
    assertThat(durationOf(id, "deploy_duration_seconds")).isNotNull();
  }

  @Test
  void log_unknownPhase_storesLinesWithoutPhase() throws Exception {
    long id = runningJob();
    assertThat(timestamp(id, "deploy_job_started_at")).isNull();
    mockMvc
        .perform(
            post("/api/agent/jobs/{id}/log", id)
                .header("Authorization", "Bearer " + token1)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lines\":[\"from a newer agent\"],\"phase\":\"bogus\"}"))
        .andExpect(status().isOk());
    assertThat(String.join("\n", logOf(id))).contains("from a newer agent");
    assertThat(timestamp(id, "deploy_job_started_at")).isNull();
  }

  private OffsetDateTime timestamp(long id, String column) {
    return jdbc.queryForObject(
        "SELECT " + column + " FROM helios_deployment WHERE id = ?", OffsetDateTime.class, id);
  }

  private Integer durationOf(long id, String column) {
    return jdbc.queryForObject(
        "SELECT " + column + " FROM helios_deployment WHERE id = ?", Integer.class, id);
  }

  // ---- contact tracking ----

  @Test
  void heartbeat_emptyLog_refreshesStatusUpdatedAt_throttled() throws Exception {
    long id = runningJob();
    jdbc.update(
        "UPDATE helios_deployment SET status_updated_at = ? WHERE id = ?",
        OffsetDateTime.now().minusMinutes(5),
        id);
    log(token1, id, "[]").andExpect(status().isOk());
    OffsetDateTime refreshed =
        jdbc.queryForObject(
            "SELECT status_updated_at FROM helios_deployment WHERE id = ?",
            OffsetDateTime.class,
            id);
    assertThat(refreshed).isAfter(OffsetDateTime.now().minusSeconds(30));

    log(token1, id, "[]").andExpect(status().isOk());
    assertThat(
            jdbc.queryForObject(
                "SELECT status_updated_at FROM helios_deployment WHERE id = ?",
                OffsetDateTime.class,
                id))
        .isEqualTo(refreshed);
  }

  @Test
  void longQuietJob_isNotMarkedUnknownByRedeploy() {
    long id = runningJob();
    jdbc.update(
        "UPDATE helios_deployment SET status_updated_at = ? WHERE id = ?",
        OffsetDateTime.now().minusMinutes(25),
        id);
    Environment env = environmentRepository.findById(ENV_1).orElseThrow();
    // agent jobs are never aged out, heartbeat or not
    assertThat(canRedeploy(env))
        .isFalse();
    assertThat(statusOf(id)).isEqualTo("IN_PROGRESS");

    jdbc.update(
        "UPDATE helios_deployment SET status = 'IN_PROGRESS', status_updated_at = ? WHERE id = ?",
        OffsetDateTime.now().minusMinutes(25),
        id);
    assertThatCode(() -> log(token1, id, "[]")).doesNotThrowAnyException();
    assertThat(canRedeploy(env))
        .isFalse();
    assertThat(statusOf(id)).isEqualTo("IN_PROGRESS");
  }

  private Boolean canRedeploy(Environment env) {
    return ReflectionTestUtils.invokeMethod(deploymentService, "canRedeploy", env);
  }

  // ---- timeout ----

  @Test
  void timeout_failsJobOfSilentAgent() {
    final long silent = runningJob();
    jdbc.update(
        "UPDATE agent SET last_seen_at = ? WHERE id = ?",
        OffsetDateTime.now().minusMinutes(11),
        agent1.getId());
    long active = insertDeployment(ENV_2, "IN_PROGRESS");
    jdbc.update(
        "UPDATE helios_deployment SET agent_id = (SELECT id FROM agent WHERE name = 'runner-2') "
            + "WHERE id = ?",
        active);
    jdbc.update(
        "UPDATE agent SET last_seen_at = now() WHERE name = 'runner-2'");

    Environment env = environmentRepository.findById(ENV_1).orElseThrow();
    assertThatThrownBy(
            () ->
                ReflectionTestUtils.invokeMethod(
                    environmentService, "validateNoBlockingActiveDeployment", env))
        .isInstanceOf(DeploymentException.class);

    timeoutService.failSilentAgentJobs();

    assertThat(statusOf(silent)).isEqualTo("FAILED");
    assertThat(statusOf(active)).isEqualTo("IN_PROGRESS");
    assertThat(
            jdbc.queryForList(
                "SELECT text FROM deployment_log_chunk WHERE deployment_id = ?",
                String.class,
                silent))
        .anyMatch(t -> t.contains("agent went silent"));
    // the existing unlock guard no longer blocks
    assertThatCode(
            () ->
                ReflectionTestUtils.invokeMethod(
                    environmentService, "validateNoBlockingActiveDeployment", env))
        .doesNotThrowAnyException();
  }

  // ---- environment DTO ----

  @Test
  void environmentDto_agentOnline_followsLastSeen_andIsFalseWithoutAgent() throws Exception {
    jdbc.update(
        "INSERT INTO environment (id, repository_id, name, enabled, locked, version) "
            + "VALUES (13, ?, 'env-no-agent', true, false, 0)",
        REPO);
    jdbc.update(
        "UPDATE agent SET last_seen_at = ? WHERE id = ?",
        OffsetDateTime.now().minusSeconds(10),
        agent1.getId());
    jdbc.update(
        "UPDATE agent SET last_seen_at = ? WHERE name = 'runner-2'",
        OffsetDateTime.now().minusMinutes(5));
    mockMvc
        .perform(get("/api/environments").header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.name=='env-1')].agentOnline", contains(true)))
        .andExpect(jsonPath("$[?(@.name=='env-2')].agentOnline", contains(false)))
        .andExpect(jsonPath("$[?(@.name=='env-no-agent')].agentOnline", contains(false)));
  }

  @Test
  void environmentDto_agentOnline_isNullWithoutAnEnabledRunnerInTheProject() throws Exception {
    jdbc.update("UPDATE agent SET last_seen_at = ?", OffsetDateTime.now().minusSeconds(10));
    jdbc.update("UPDATE agent SET enabled = false");
    mockMvc
        .perform(get("/api/environments").header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.name=='env-1')].agentOnline", contains(nullValue())))
        .andExpect(jsonPath("$[?(@.name=='env-2')].agentOnline", contains(nullValue())));

    // An enabled runner in the project makes the others count as offline, not as missing.
    jdbc.update("UPDATE agent SET enabled = true WHERE name = 'runner-2'");
    mockMvc
        .perform(get("/api/environments").header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.name=='env-1')].agentOnline", contains(false)))
        .andExpect(jsonPath("$[?(@.name=='env-2')].agentOnline", contains(true)));
  }

  // ---- races, status and log edge cases ----

  @Test
  void timeout_doesNotOverwriteStatusReportedAfterCandidateRead() {
    long id = runningJob();
    jdbc.update(
        "UPDATE agent SET last_seen_at = ? WHERE id = ?",
        OffsetDateTime.now().minusMinutes(11),
        agent1.getId());
    // the agent's report commits after the sweep read its candidates, before the locked re-check
    jdbc.update("UPDATE helios_deployment SET status = 'DEPLOYMENT_SUCCESS' WHERE id = ?", id);

    timeoutService.failIfStillSilent(id, OffsetDateTime.now().minusMinutes(10));

    assertThat(statusOf(id)).isEqualTo("DEPLOYMENT_SUCCESS");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_log_chunk", Long.class))
        .isZero();
  }

  @Test
  void timeout_doesNotFailJobWhenAgentWasSeenAfterCandidateRead() {
    long id = runningJob();
    jdbc.update(
        "UPDATE agent SET last_seen_at = now() WHERE id = ?", agent1.getId());

    timeoutService.failIfStillSilent(id, OffsetDateTime.now().minusMinutes(10));

    assertThat(statusOf(id)).isEqualTo("IN_PROGRESS");
  }

  @Test
  void statusSuccess_doesNotBumpOrCheckEnvironmentVersion() throws Exception {
    long id = runningJob();
    jdbc.update("UPDATE environment SET version = 7 WHERE id = ?", ENV_1);
    reportStatus(token1, id, "DEPLOYMENT_SUCCESS").andExpect(status().isOk());
    assertThat(
            jdbc.queryForObject(
                "SELECT version FROM environment WHERE id = ?", Integer.class, ENV_1))
        .isEqualTo(7);
    assertThat(
            jdbc.queryForObject(
                "SELECT deployed_at FROM environment WHERE id = ?", OffsetDateTime.class, ENV_1))
        .isNotNull();
  }

  @Test
  void log_afterSystemLineOnTruncatedLog_addsNoSecondMarker() throws Exception {
    long id = runningJob();
    jdbc.update(
        "INSERT INTO deployment_log_chunk (deployment_id, seq, text, created_at) "
            + "VALUES (?, 0, repeat('x', ?), now())",
        id,
        CAP - 10);
    log(token1, id, "[\"" + "y".repeat(100) + "\"]").andExpect(status().isOk());
    jobService.appendSystemLine(id, "agent went silent");
    log(token1, id, "[\"more\"]").andExpect(status().isOk());
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM deployment_log_chunk WHERE deployment_id = ? AND text = ?",
                Integer.class,
                id,
                AgentJobService.TRUNCATION_MARKER))
        .isEqualTo(1);
  }

  @Test
  void log_forTerminalJob_isIgnoredWithOk_andTellsTheAgentToStop() throws Exception {
    long id = runningJob();
    reportStatus(token1, id, "FAILED").andExpect(status().isOk());
    log(token1, id, "[\"late\"]")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelRequested", is(true)));
    assertThat(jdbc.queryForObject("SELECT count(*) FROM deployment_log_chunk", Long.class))
        .isZero();
  }

  // ---- claim and abandoned jobs ----

  @Test
  void claim_neverTakesGithubMarkedQueuedRow_inAgentEnvironment() throws Exception {
    long github =
        insertDeployment(ENV_1, "QUEUED", OffsetDateTime.now().minusMinutes(5), "GITHUB");
    poll(token1).andExpect(status().isNoContent());
    assertThat(statusOf(github)).isEqualTo("QUEUED");
    assertThat(
            jdbc.queryForObject(
                "SELECT agent_id FROM helios_deployment WHERE id = ?", Long.class, github))
        .isNull();

    long agentRow = insertDeployment(ENV_1, "QUEUED");
    poll(token1).andExpect(jsonPath("$.jobId", is((int) agentRow)));
    assertThat(statusOf(github)).isEqualTo("QUEUED");
  }

  @Test
  void poll_failsTheAgentsOwnAbandonedJob_andClaimsTheNext() throws Exception {
    long abandoned = runningJob();
    long othersRunning = insertDeployment(ENV_2, "IN_PROGRESS");
    jdbc.update(
        "UPDATE helios_deployment SET agent_id = (SELECT id FROM agent WHERE name = 'runner-2') "
            + "WHERE id = ?",
        othersRunning);
    long queued = insertDeployment(ENV_1, "QUEUED");

    poll(token1).andExpect(status().isOk()).andExpect(jsonPath("$.jobId", is((int) queued)));

    assertThat(statusOf(abandoned)).isEqualTo("FAILED");
    assertThat(logOf(abandoned)).containsExactly(AgentJobService.ABANDONED_LINE);
    assertThat(statusOf(queued)).isEqualTo("IN_PROGRESS");
    assertThat(statusOf(othersRunning)).isEqualTo("IN_PROGRESS");
    assertThat(logOf(othersRunning)).isEmpty();
  }

  @Test
  void poll_withoutQueuedJob_stillFreesTheEnvironmentOfAnAbandonedJob() throws Exception {
    long abandoned = runningJob();
    poll(token1).andExpect(status().isNoContent());
    assertThat(statusOf(abandoned)).isEqualTo("FAILED");
    Environment env = environmentRepository.findById(ENV_1).orElseThrow();
    assertThat(canRedeploy(env)).isTrue();
    // a late report of the restarted agent's old job is refused, not re-applied
    reportStatus(token1, abandoned, "DEPLOYMENT_SUCCESS").andExpect(status().isConflict());
  }

  @Test
  void log_withNulCharacter_isStored() throws Exception {
    long id = runningJob();
    log(token1, id, "[\"a\\u0000b\"]").andExpect(status().isOk());
    assertThat(logOf(id)).containsExactly("a" + AgentJobService.NUL_REPLACEMENT + "b");
  }

  @Test
  void status_repeatedForFinishedJob_tellsTheAgentToStop() throws Exception {
    long id = runningJob();
    reportStatus(token1, id, "FAILED").andExpect(jsonPath("$.cancelRequested", is(false)));
    reportStatus(token1, id, "FAILED")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelRequested", is(true)));
  }

  // ---- failure email ----

  @Test
  void status_failed_emailsTheCreatorOnce() throws Exception {
    long id = runningJobWithCreator();
    reportStatus(token1, id, "FAILED").andExpect(status().isOk());
    // a repeated report changes nothing and sends nothing
    reportStatus(token1, id, "FAILED").andExpect(status().isOk());

    verifyOneFailureEmailToCreator();
  }

  @Test
  void status_successOrCancelled_emailsNobody() throws Exception {
    long succeeded = runningJobWithCreator();
    reportStatus(token1, succeeded, "DEPLOYMENT_SUCCESS").andExpect(status().isOk());
    long cancelled = runningJobWithCreator();
    reportStatus(token1, cancelled, "CANCELLED").andExpect(status().isOk());

    verify(notificationPublisher, never()).send(any(), any());
  }

  @Test
  void poll_abandonedJob_emailsTheCreatorOnce() throws Exception {
    long abandoned = runningJobWithCreator();
    poll(token1).andExpect(status().isNoContent());
    poll(token1).andExpect(status().isNoContent());

    assertThat(statusOf(abandoned)).isEqualTo("FAILED");
    verifyOneFailureEmailToCreator();
  }

  @Test
  void timeout_silentAgent_emailsTheCreatorOnce() {
    long silent = runningJobWithCreator();
    jdbc.update(
        "UPDATE agent SET last_seen_at = ? WHERE id = ?",
        OffsetDateTime.now().minusMinutes(11),
        agent1.getId());

    timeoutService.failSilentAgentJobs();
    timeoutService.failSilentAgentJobs();

    assertThat(statusOf(silent)).isEqualTo("FAILED");
    verifyOneFailureEmailToCreator();
  }
}
