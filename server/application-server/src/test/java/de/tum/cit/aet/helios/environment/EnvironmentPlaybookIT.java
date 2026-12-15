package de.tum.cit.aet.helios.environment;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.tum.cit.aet.helios.HeliosIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The playbook of an environment: its override when set, else the project default from the
 * repository settings. The override is edited through {@code PUT /api/environments/{id}}.
 */
class EnvironmentPlaybookIT extends HeliosIntegrationTest {

  private static final long REPO = 1L;
  private static final long ENV = 11L;
  private static final long USER = 42L;

  @BeforeEach
  void seed() {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("TRUNCATE TABLE repository CASCADE");
    jdbc.execute("TRUNCATE TABLE \"user\" CASCADE");
    jdbc.update(
        "INSERT INTO repository (repository_id, has_issues, has_projects, has_wiki, is_archived, "
            + "is_disabled, is_private, stargazers_count, watchers_count, name_with_owner) "
            + "VALUES (?, false, false, false, false, false, false, 0, 0, ?)",
        REPO,
        "ls1intum/repo-a");
    jdbc.update(
        "INSERT INTO repository_settings (repository_id, playbook_repository, playbook_branch, "
            + "playbook_path) VALUES (?, 'ls1intum/artemis-ansible', 'main', 'default.yml')",
        REPO);
    // version=0: Environment is @Version-optimistic-locked, so a raw insert seeds a version.
    jdbc.update(
        "INSERT INTO environment (id, repository_id, enabled, locked, name, version) "
            + "VALUES (?, ?, true, false, 'a-staging', 0)",
        ENV,
        REPO);
  }

  @Test
  void shouldUseProjectDefaultWhenNoOverride() throws Exception {
    mockMvc
        .perform(get("/api/environments/{id}", ENV).header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.playbookOverride").doesNotExist())
        .andExpect(jsonPath("$.effectivePlaybook.repository").value("ls1intum/artemis-ansible"))
        .andExpect(jsonPath("$.effectivePlaybook.branch").value("main"))
        .andExpect(jsonPath("$.effectivePlaybook.path").value("default.yml"))
        .andExpect(
            jsonPath("$.effectivePlaybook.htmlUrl")
                .value("https://github.com/ls1intum/artemis-ansible/blob/main/default.yml"))
        .andExpect(jsonPath("$.effectivePlaybookIsDefault").value(true));
  }

  @Test
  void shouldPreferOverride() throws Exception {
    mockMvc
        .perform(update(override("ls1intum/other", "feature/x", "deploy/env.yaml")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.playbookOverride.repository").value("ls1intum/other"))
        .andExpect(jsonPath("$.effectivePlaybook.repository").value("ls1intum/other"))
        .andExpect(jsonPath("$.effectivePlaybook.branch").value("feature/x"))
        .andExpect(jsonPath("$.effectivePlaybook.path").value("deploy/env.yaml"))
        .andExpect(jsonPath("$.effectivePlaybookIsDefault").value(false));

    mockMvc
        .perform(get("/api/environments/{id}", ENV).header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effectivePlaybook.repository").value("ls1intum/other"))
        .andExpect(jsonPath("$.effectivePlaybookIsDefault").value(false));
  }

  @Test
  void shouldClearOverrideWhenAllEmpty() throws Exception {
    mockMvc
        .perform(update(override("ls1intum/other", "main", "env.yml")))
        .andExpect(status().isOk());

    // An update without the override leaves it unchanged.
    mockMvc
        .perform(update(""))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.playbookOverride.repository").value("ls1intum/other"));

    mockMvc
        .perform(update(override("", "", "")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.playbookOverride").doesNotExist())
        .andExpect(jsonPath("$.effectivePlaybook.path").value("default.yml"))
        .andExpect(jsonPath("$.effectivePlaybookIsDefault").value(true));
  }

  @Test
  void shouldRejectPartialOverride() throws Exception {
    mockMvc
        .perform(update(override("ls1intum/other", "", "")))
        .andExpect(status().isBadRequest());

    mockMvc
        .perform(get("/api/environments/{id}", ENV).header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(jsonPath("$.playbookOverride").doesNotExist());
  }

  @Test
  void shouldRejectStrayEmptyFieldInsteadOfClearing() throws Exception {
    mockMvc
        .perform(update(override("ls1intum/other", "main", "env.yml")))
        .andExpect(status().isOk());

    mockMvc
        .perform(update(",\"playbookOverride\":{\"repository\":\"\"}"))
        .andExpect(status().isBadRequest());

    mockMvc
        .perform(get("/api/environments/{id}", ENV).header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(jsonPath("$.playbookOverride.repository").value("ls1intum/other"));
  }

  @Test
  void shouldRejectInvalidOverride() throws Exception {
    mockMvc
        .perform(update(override("ls1intum/other", "main", "../x.yml")))
        .andExpect(status().isBadRequest());

    mockMvc
        .perform(get("/api/environments/{id}", ENV).header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(jsonPath("$.playbookOverride").doesNotExist());
  }

  @Test
  void shouldIncludeProjectDefaultInLockResponse() throws Exception {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.update("UPDATE environment SET type = 'TEST' WHERE id = ?", ENV);
    jdbc.update(
        "INSERT INTO \"user\" (id, followers, following, login) VALUES (?, 0, 0, 'alice')",
        USER);

    mockMvc
        .perform(
            put("/api/environments/{id}/lock", ENV)
                .with(
                    SecurityMockMvcRequestPostProcessors.jwt()
                        .jwt(jwt -> jwt.claim("github_id", String.valueOf(USER)))
                        .authorities(new SimpleGrantedAuthority("ROLE_WRITE")))
                .with(SecurityMockMvcRequestPostProcessors.csrf())
                .header(X_REPOSITORY_ID, String.valueOf(REPO)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.locked").value(true))
        .andExpect(jsonPath("$.effectivePlaybook.path").value("default.yml"))
        .andExpect(jsonPath("$.effectivePlaybookIsDefault").value(true));
  }

  private static String override(String repository, String branch, String path) {
    return ",\"playbookOverride\":{\"repository\":\"" + repository + "\",\"branch\":\""
        + branch + "\",\"path\":\"" + path + "\"}";
  }

  private MockHttpServletRequestBuilder update(String extraFields) {
    return put("/api/environments/{id}", ENV)
        .with(
            SecurityMockMvcRequestPostProcessors.jwt()
                .authorities(new SimpleGrantedAuthority("ROLE_MAINTAINER")))
        .with(SecurityMockMvcRequestPostProcessors.csrf())
        .header(X_REPOSITORY_ID, String.valueOf(REPO))
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            "{\"id\":" + ENV + ",\"name\":\"a-staging\",\"enabled\":true" + extraFields + "}");
  }
}
