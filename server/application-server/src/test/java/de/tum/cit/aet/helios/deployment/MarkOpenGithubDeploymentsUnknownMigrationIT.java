package de.tum.cit.aet.helios.deployment;

import static org.assertj.core.api.Assertions.assertThat;

import de.tum.cit.aet.helios.HeliosIntegrationTest;
import java.sql.Connection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/**
 * V65 closes the GitHub deployments that were still open when Helios stopped ingesting them. The
 * state of a pre-2.0.0 installation is seeded and the (idempotent) script is run against it.
 */
class MarkOpenGithubDeploymentsUnknownMigrationIT extends HeliosIntegrationTest {

  private static final String SCRIPT = "db/migration/V65__mark_open_github_deployments_unknown.sql";
  private static final long REPO = 1L;
  private static final long ENV = 301L;

  private JdbcTemplate jdbc;

  @BeforeEach
  void seed() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("TRUNCATE TABLE repository CASCADE");
    jdbc.update(
        "INSERT INTO repository (repository_id, has_issues, has_projects, has_wiki, is_archived, "
            + "is_disabled, is_private, stargazers_count, watchers_count, name_with_owner) "
            + "VALUES (?, false, false, false, false, false, false, 0, 0, ?)",
        REPO,
        "ls1intum/repo-a");
    jdbc.update(
        "INSERT INTO environment (id, repository_id, name, enabled, locked) "
            + "VALUES (?, ?, 'env', true, false)",
        ENV,
        REPO);
  }

  @Test
  void migration_isApplied() {
    Boolean success =
        jdbc.queryForObject(
            "SELECT success FROM flyway_schema_history WHERE version = '65'", Boolean.class);
    assertThat(success).isTrue();
  }

  @Test
  void migration_marksOpenDeploymentsUnknown_andKeepsFinishedOnes() throws Exception {
    insertDeployment(1, "PENDING");
    insertDeployment(2, "WAITING");
    insertDeployment(3, "QUEUED");
    insertDeployment(4, "IN_PROGRESS");
    insertDeployment(5, "SUCCESS");
    insertDeployment(6, "FAILURE");
    insertDeployment(7, "INACTIVE");

    try (Connection connection = dataSource.getConnection()) {
      ScriptUtils.executeSqlScript(connection, new ClassPathResource(SCRIPT));
    }

    assertThat(state(1)).isEqualTo("UNKNOWN");
    assertThat(state(2)).isEqualTo("UNKNOWN");
    assertThat(state(3)).isEqualTo("UNKNOWN");
    assertThat(state(4)).isEqualTo("UNKNOWN");
    assertThat(state(5)).isEqualTo("SUCCESS");
    assertThat(state(6)).isEqualTo("FAILURE");
    assertThat(state(7)).isEqualTo("INACTIVE");
  }

  private void insertDeployment(long id, String state) {
    jdbc.update(
        "INSERT INTO deployment (id, environment_id, repository_id, state, created_at, updated_at) "
            + "VALUES (?, ?, ?, ?, NOW(), NOW())",
        id,
        ENV,
        REPO,
        state);
  }

  private String state(long id) {
    return jdbc.queryForObject("SELECT state FROM deployment WHERE id = ?", String.class, id);
  }
}
