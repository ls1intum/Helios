package de.tum.cit.aet.helios.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.tum.cit.aet.helios.HeliosIntegrationTest;
import de.tum.cit.aet.helios.agent.dto.CreateAgentResponse;
import de.tum.cit.aet.helios.filters.RepositoryContext;
import java.time.OffsetDateTime;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

class AgentSecurityIT extends HeliosIntegrationTest {

  private static final long REPO_A = 1L;
  private static final long REPO_B = 2L;
  private static final long ENV_A1 = 11L;
  private static final long ENV_A2 = 12L;
  private static final long ENV_B1 = 21L;

  @Autowired private AgentService agentService;
  @Autowired private AgentRepository agentRepository;
  @Autowired private ObjectMapper objectMapper;

  @BeforeEach
  void seed() {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("TRUNCATE TABLE repository CASCADE");
    jdbc.execute("TRUNCATE TABLE agent CASCADE");
    insertRepo(jdbc, REPO_A, "ls1intum/repo-a");
    insertRepo(jdbc, REPO_B, "ls1intum/repo-b");
    insertEnv(jdbc, ENV_A1, REPO_A, "a-1");
    insertEnv(jdbc, ENV_A2, REPO_A, "a-2");
    insertEnv(jdbc, ENV_B1, REPO_B, "b-1");
  }

  private static void insertRepo(JdbcTemplate jdbc, long id, String name) {
    jdbc.update(
        "INSERT INTO repository (repository_id, has_issues, has_projects, has_wiki, is_archived, "
            + "is_disabled, is_private, stargazers_count, watchers_count, name_with_owner) "
            + "VALUES (?, false, false, false, false, false, false, 0, 0, ?)",
        id,
        name);
  }

  private static void insertEnv(JdbcTemplate jdbc, long id, long repoId, String name) {
    jdbc.update(
        "INSERT INTO environment (id, repository_id, name, enabled, locked) "
            + "VALUES (?, ?, ?, true, false)",
        id,
        repoId,
        name);
  }

  private static RequestPostProcessor admin() {
    return SecurityMockMvcRequestPostProcessors.jwt()
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  private String register(String enrollmentToken) throws Exception {
    String body =
        mockMvc
            .perform(
                post("/api/agent/register")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enrollmentToken\":\"" + enrollmentToken + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.agentName").value("runner-1"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(body).get("agentToken").asText();
  }

  private String newEnrollmentToken() {
    return createAgent("runner-1", Set.of(ENV_A1)).enrollmentToken();
  }

  /** Service calls normally run inside a request, where the repository context is set. */
  private CreateAgentResponse createAgent(String name, Set<Long> environmentIds) {
    RepositoryContext.setRepositoryId(String.valueOf(REPO_A));
    try {
      return agentService.create(name, environmentIds);
    } finally {
      RepositoryContext.clear();
    }
  }

  @Test
  void register_validEnrollmentToken_returnsAgentToken() throws Exception {
    String agentToken = register(newEnrollmentToken());
    assertThat(agentToken).matches("agt-\\d+-[A-Za-z0-9_-]{43}");
    Agent agent = agentRepository.findAll().getFirst();
    assertThat(agent.getEnrollmentTokenHash()).isNull();
    assertThat(agent.getTokenHash()).isNotNull().isNotEqualTo(agentToken);
  }

  @Test
  void register_isSingleUse() throws Exception {
    String enrollment = newEnrollmentToken();
    register(enrollment);
    mockMvc
        .perform(
            post("/api/agent/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enrollmentToken\":\"" + enrollment + "\"}"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void register_unknownToken_unauthorized() throws Exception {
    mockMvc
        .perform(
            post("/api/agent/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enrollmentToken\":\"enr-nope\"}"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void poll_withoutToken_unauthorized() throws Exception {
    mockMvc.perform(post("/api/agent/poll")).andExpect(status().isUnauthorized());
  }

  @Test
  void poll_withWrongToken_unauthorized() throws Exception {
    String token = register(newEnrollmentToken());
    mockMvc
        .perform(
            post("/api/agent/poll")
                .header("Authorization", "Bearer " + token.substring(0, token.length() - 1) + "x"))
        .andExpect(status().isUnauthorized());
    mockMvc
        .perform(post("/api/agent/poll").header("Authorization", "Bearer garbage"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void poll_withValidToken_updatesLastSeenAt() throws Exception {
    String token = register(newEnrollmentToken());
    assertThat(agentRepository.findAll().getFirst().getLastSeenAt()).isNull();

    mockMvc
        .perform(post("/api/agent/poll").header("Authorization", "Bearer " + token))
        .andExpect(status().isNoContent());
    OffsetDateTime first = agentRepository.findAll().getFirst().getLastSeenAt();
    assertThat(first).isNotNull();

    // within 30 s the stored value is not rewritten
    mockMvc
        .perform(post("/api/agent/poll").header("Authorization", "Bearer " + token))
        .andExpect(status().isNoContent());
    assertThat(agentRepository.findAll().getFirst().getLastSeenAt())
        .isEqualTo(first);
  }

  @Test
  void poll_updatesLastSeenAt_whenStoredValueIsOlderThan30s() throws Exception {
    String token = register(newEnrollmentToken());
    OffsetDateTime old = OffsetDateTime.now().minusMinutes(5);
    new JdbcTemplate(dataSource).update("UPDATE agent SET last_seen_at = ?", old);

    mockMvc
        .perform(post("/api/agent/poll").header("Authorization", "Bearer " + token))
        .andExpect(status().isNoContent());
    assertThat(agentRepository.findAll().getFirst().getLastSeenAt()).isAfter(old.plusMinutes(4));
  }

  @Test
  void poll_withDisabledAgent_unauthorized() throws Exception {
    String token = register(newEnrollmentToken());
    Agent agent = agentRepository.findAll().getFirst();
    RepositoryContext.setRepositoryId(String.valueOf(REPO_A));
    try {
      agentService.setEnabled(agent.getId(), false);
    } finally {
      RepositoryContext.clear();
    }
    mockMvc
        .perform(post("/api/agent/poll").header("Authorization", "Bearer " + token))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void nonAgentPaths_unaffected() throws Exception {
    mockMvc
        .perform(get("/api/environments").header(X_REPOSITORY_ID, String.valueOf(REPO_A)))
        .andExpect(status().isOk());
    // protected endpoints of the main chain still demand authentication
    newEnrollmentToken();
    mockMvc
        .perform(
            put("/api/agents/1/enabled")
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false}"))
        .andExpect(status().is4xxClientError());
    assertThat(agentRepository.findAll().getFirst().isEnabled()).isTrue();
  }

  // ---- admin API ----

  @Test
  void admin_requiresAdminRole() throws Exception {
    mockMvc
        .perform(
            post("/api/agents")
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"x\",\"environmentIds\":[]}"))
        .andExpect(status().is4xxClientError());
    mockMvc
        .perform(
            post("/api/agents")
                .with(
                    SecurityMockMvcRequestPostProcessors.jwt()
                        .authorities(new SimpleGrantedAuthority("ROLE_WRITE")))
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"x\",\"environmentIds\":[]}"))
        .andExpect(status().isForbidden());
    assertThat(agentRepository.count()).isZero();
  }

  @Test
  void admin_create_returnsEnrollmentTokenOnce_andList() throws Exception {
    mockMvc
        .perform(
            post("/api/agents")
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"runner-1\",\"environmentIds\":[" + ENV_A1 + "]}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.name").value("runner-1"))
        .andExpect(jsonPath("$.enrollmentToken", startsWith("enr-")));

    String list =
        mockMvc
            .perform(
                get("/api/agents")
                    .with(admin())
                    .header(X_REPOSITORY_ID, String.valueOf(REPO_A)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].name").value("runner-1"))
            .andExpect(jsonPath("$[0].enabled").value(true))
            .andExpect(jsonPath("$[0].online").value(false))
            .andExpect(jsonPath("$[0].environmentIds[0]").value((int) ENV_A1))
            .andReturn()
            .getResponse()
            .getContentAsString();
    JsonNode node = objectMapper.readTree(list);
    assertThat(node.get(0).has("enrollmentToken")).isFalse();
    assertThat(node.get(0).has("tokenHash")).isFalse();
  }

  @Test
  void admin_create_foreignEnvironment_badRequest() throws Exception {
    mockMvc
        .perform(
            post("/api/agents")
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"runner-1\",\"environmentIds\":[" + ENV_B1 + "]}"))
        .andExpect(status().isBadRequest());
    assertThat(agentRepository.count()).isZero();
  }

  @Test
  void admin_create_environmentServedByAnotherAgent_conflict() throws Exception {
    createAgent("first", Set.of(ENV_A1));
    mockMvc
        .perform(
            post("/api/agents")
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"second\",\"environmentIds\":[" + ENV_A1 + "]}"))
        .andExpect(status().isConflict());
    assertThat(agentRepository.count()).isEqualTo(1);
  }

  @Test
  void admin_setEnabled_andDisabledAgentIsRefused() throws Exception {
    String token = register(newEnrollmentToken());
    Long id = agentRepository.findAll().getFirst().getId();
    mockMvc
        .perform(
            put("/api/agents/{id}/enabled", id)
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false}"))
        .andExpect(status().isOk());
    mockMvc
        .perform(post("/api/agent/poll").header("Authorization", "Bearer " + token))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void admin_assignEnvironments_replacesSet_andValidates() throws Exception {
    newEnrollmentToken();
    Long id = agentRepository.findAll().getFirst().getId();
    String url = "/api/agents/" + id + "/environments";

    mockMvc
        .perform(
            put(url)
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"environmentIds\":[" + ENV_A2 + "]}"))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            get("/api/agents").with(admin()).header(X_REPOSITORY_ID, String.valueOf(REPO_A)))
        .andExpect(jsonPath("$[0].environmentIds.length()").value(1))
        .andExpect(jsonPath("$[0].environmentIds[0]").value((int) ENV_A2));

    mockMvc
        .perform(
            put(url)
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"environmentIds\":[" + ENV_B1 + "]}"))
        .andExpect(status().isBadRequest());

    createAgent("other", Set.of(ENV_A1));
    mockMvc
        .perform(
            put(url)
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"environmentIds\":[" + ENV_A1 + "]}"))
        .andExpect(status().isConflict());

    // re-assigning an environment the agent already serves is not a conflict
    mockMvc
        .perform(
            put(url)
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_A))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"environmentIds\":[" + ENV_A2 + "]}"))
        .andExpect(status().isOk());
  }

  @Test
  void admin_ofOtherRepository_cannotSeeOrManageAgent_forbidden() throws Exception {
    createAgent("a-agent", Set.of(ENV_A1));
    Long id = agentRepository.findAll().getFirst().getId();

    mockMvc
        .perform(get("/api/agents").with(admin()).header(X_REPOSITORY_ID, String.valueOf(REPO_B)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));
    mockMvc
        .perform(
            put("/api/agents/{id}/enabled", id)
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false}"))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(
            put("/api/agents/{id}/environments", id)
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"environmentIds\":[" + ENV_B1 + "]}"))
        .andExpect(status().isForbidden());
    assertThat(agentRepository.findAll().getFirst().isEnabled()).isTrue();
  }

  @Test
  void admin_agentWithoutEnvironments_isVisibleAndClaimableByAnyRepository() throws Exception {
    createAgent("free", Set.of());
    Long id = agentRepository.findAll().getFirst().getId();

    mockMvc
        .perform(get("/api/agents").with(admin()).header(X_REPOSITORY_ID, String.valueOf(REPO_B)))
        .andExpect(jsonPath("$.length()").value(1));
    mockMvc
        .perform(
            put("/api/agents/{id}/environments", id)
                .with(admin())
                .header(X_REPOSITORY_ID, String.valueOf(REPO_B))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"environmentIds\":[" + ENV_B1 + "]}"))
        .andExpect(status().isOk());
    // now claimed by repository B: gone from A's list
    mockMvc
        .perform(get("/api/agents").with(admin()).header(X_REPOSITORY_ID, String.valueOf(REPO_A)))
        .andExpect(jsonPath("$.length()").value(0));
  }

  @Test
  void list_online_followsOfflineAfterDefault() throws Exception {
    createAgent("a-agent", Set.of(ENV_A1));
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.update("UPDATE agent SET last_seen_at = ?", OffsetDateTime.now().minusSeconds(30));
    mockMvc
        .perform(get("/api/agents").with(admin()).header(X_REPOSITORY_ID, String.valueOf(REPO_A)))
        .andExpect(jsonPath("$[0].online").value(true));
    jdbc.update("UPDATE agent SET last_seen_at = ?", OffsetDateTime.now().minusSeconds(90));
    mockMvc
        .perform(get("/api/agents").with(admin()).header(X_REPOSITORY_ID, String.valueOf(REPO_A)))
        .andExpect(jsonPath("$[0].online").value(false));
  }

  @Test
  void reEnabledAgent_cannotReuseOldToken() throws Exception {
    final String token = register(newEnrollmentToken());
    Long id = agentRepository.findAll().getFirst().getId();
    RepositoryContext.setRepositoryId(String.valueOf(REPO_A));
    try {
      agentService.setEnabled(id, false);
      agentService.setEnabled(id, true);
    } finally {
      RepositoryContext.clear();
    }
    assertThat(agentRepository.findById(id).orElseThrow().getTokenHash()).isNull();
    mockMvc
        .perform(post("/api/agent/poll").header("Authorization", "Bearer " + token))
        .andExpect(status().isUnauthorized());
  }
}
