package de.tum.cit.aet.helios.gitreposettings;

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
 * Guards the write-on-GET fix: {@code GET /api/settings/{id}/settings} must be a pure read. For a
 * repository with no settings row it returns transient defaults and persists nothing. Previously a
 * GET INSERTed a row as a side effect, and a plain GET must never write.
 */
class GitRepoSettingsIT extends HeliosIntegrationTest {

  private static final long REPO = 1L;
  private static final String VALID_DEFAULT =
      "{\"playbookRepository\":\"ls1intum/artemis-ansible\","
          + "\"playbookBranch\":\"main\",\"playbookPath\":\"deploy.yml\"}";

  @BeforeEach
  void seed() {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("TRUNCATE TABLE repository CASCADE");
    insertRepo(jdbc, REPO, "ls1intum/repo-a");
  }

  @Test
  void getSettingsReturnsDefaultsAndDoesNotPersistARow() throws Exception {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    assertSettingsRowCount(jdbc, 0);

    mockMvc
        .perform(get("/api/settings/{id}/settings", REPO))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.lockExpirationThreshold").value(60))
        .andExpect(jsonPath("$.lockReservationThreshold").value(30));

    // The GET must not have created a settings row (write-on-GET regression).
    assertSettingsRowCount(jdbc, 0);

    // A second GET is still a pure read.
    mockMvc.perform(get("/api/settings/{id}/settings", REPO)).andExpect(status().isOk());
    assertSettingsRowCount(jdbc, 0);
  }

  @Test
  void putSettingsCreatesRowForRepositoryWithNoSettings() throws Exception {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    assertSettingsRowCount(jdbc, 0);

    mockMvc
        .perform(
            put("/api/settings/{id}/settings", REPO)
                .with(
                    SecurityMockMvcRequestPostProcessors.jwt()
                        .authorities(new SimpleGrantedAuthority("ROLE_MAINTAINER")))
                .with(SecurityMockMvcRequestPostProcessors.csrf())
                .header(X_REPOSITORY_ID, String.valueOf(REPO))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"lockExpirationThreshold\":120,\"lockReservationThreshold\":60}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.lockExpirationThreshold").value(120))
        .andExpect(jsonPath("$.lockReservationThreshold").value(60));

    // Save on a repo whose settings row was never created must create it (previously a 400).
    assertSettingsRowCount(jdbc, 1);
  }

  @Test
  void shouldStoreProjectDefaultPlaybook() throws Exception {
    mockMvc
        .perform(
            putSettings(
                "ROLE_MAINTAINER",
                "{\"playbookRepository\":\"ls1intum/artemis-ansible\","
                    + "\"playbookBranch\":\"feature/helios-runner-wrappers\","
                    + "\"playbookPath\":\"playbooks/deploy.yml\"}"))
        .andExpect(status().isOk());

    mockMvc
        .perform(get("/api/settings/{id}/settings", REPO))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.playbookRepository").value("ls1intum/artemis-ansible"))
        .andExpect(jsonPath("$.playbookBranch").value("feature/helios-runner-wrappers"))
        .andExpect(jsonPath("$.playbookPath").value("playbooks/deploy.yml"));

    // A request without the playbook keys leaves the default unchanged; all-empty clears it.
    mockMvc
        .perform(putSettings("ROLE_MAINTAINER", "{\"lockExpirationThreshold\":120}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.playbookRepository").value("ls1intum/artemis-ansible"));
    mockMvc
        .perform(
            putSettings(
                "ROLE_MAINTAINER",
                "{\"playbookRepository\":\"\",\"playbookBranch\":\"\","
                    + "\"playbookPath\":\"\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.playbookRepository").doesNotExist());
  }

  @Test
  void shouldRejectPartialProjectDefault() throws Exception {
    mockMvc
        .perform(
            putSettings(
                "ROLE_MAINTAINER", "{\"playbookRepository\":\"ls1intum/artemis-ansible\"}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void shouldRejectStrayEmptyFieldInsteadOfClearing() throws Exception {
    mockMvc
        .perform(putSettings("ROLE_MAINTAINER", VALID_DEFAULT))
        .andExpect(status().isOk());

    mockMvc
        .perform(putSettings("ROLE_MAINTAINER", "{\"playbookRepository\":\"\"}"))
        .andExpect(status().isBadRequest());

    mockMvc
        .perform(get("/api/settings/{id}/settings", REPO))
        .andExpect(jsonPath("$.playbookRepository").value("ls1intum/artemis-ansible"));
  }

  @Test
  void shouldRejectInvalidProjectDefault() throws Exception {
    mockMvc
        .perform(
            putSettings(
                "ROLE_MAINTAINER",
                "{\"playbookRepository\":\"ls1intum/artemis-ansible\","
                    + "\"playbookBranch\":\"main\",\"playbookPath\":\"../x.yml\"}"))
        .andExpect(status().isBadRequest());
    assertSettingsRowCount(new JdbcTemplate(dataSource), 0);
  }

  @Test
  void shouldRefuseProjectDefaultFromNonMaintainer() throws Exception {
    mockMvc
        .perform(
            putSettings(
                "ROLE_WRITE",
                "{\"playbookRepository\":\"ls1intum/artemis-ansible\","
                    + "\"playbookBranch\":\"main\",\"playbookPath\":\"deploy.yml\"}"))
        .andExpect(status().isForbidden());
    assertSettingsRowCount(new JdbcTemplate(dataSource), 0);
  }

  private MockHttpServletRequestBuilder putSettings(String role, String body) {
    return put("/api/settings/{id}/settings", REPO)
        .with(
            SecurityMockMvcRequestPostProcessors.jwt()
                .authorities(new SimpleGrantedAuthority(role)))
        .with(SecurityMockMvcRequestPostProcessors.csrf())
        .header(X_REPOSITORY_ID, String.valueOf(REPO))
        .contentType(MediaType.APPLICATION_JSON)
        .content(body);
  }

  private static void assertSettingsRowCount(JdbcTemplate jdbc, int expected) {
    Integer count =
        jdbc.queryForObject(
            "SELECT count(*) FROM repository_settings WHERE repository_id = ?",
            Integer.class,
            REPO);
    if (count == null || count != expected) {
      throw new AssertionError(
          "expected " + expected + " repository_settings rows but found " + count);
    }
  }

  private static void insertRepo(JdbcTemplate jdbc, long id, String nameWithOwner) {
    jdbc.update(
        "INSERT INTO repository (repository_id, has_issues, has_projects, has_wiki, is_archived, "
            + "is_disabled, is_private, stargazers_count, watchers_count, name_with_owner) "
            + "VALUES (?, false, false, false, false, false, false, 0, 0, ?)",
        id,
        nameWithOwner);
  }
}
