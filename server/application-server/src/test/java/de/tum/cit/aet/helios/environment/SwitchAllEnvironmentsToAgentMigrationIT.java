package de.tum.cit.aet.helios.environment;

import static org.assertj.core.api.Assertions.assertThat;

import de.tum.cit.aet.helios.HeliosIntegrationTest;
import java.sql.Connection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/**
 * V64 retires the GitHub deployment method. Flyway applied it when the context started, so the
 * column defaults are checked directly; the data changes are checked by seeding the state of a
 * pre-2.0.0 installation and running the (idempotent) script against it.
 */
class SwitchAllEnvironmentsToAgentMigrationIT extends HeliosIntegrationTest {

  private static final String SCRIPT = "db/migration/V64__switch_all_environments_to_agent.sql";
  private static final long REPO = 1L;
  private static final long GITHUB_ENV = 201L;
  private static final long AGENT_ENV = 202L;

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
  }

  @Test
  void migration_isApplied() {
    Boolean success =
        jdbc.queryForObject(
            "SELECT success FROM flyway_schema_history WHERE version = '64'", Boolean.class);
    assertThat(success).isTrue();
  }

  @Test
  void newEnvironmentsAndDeployments_defaultToAgent() {
    insertEnvironment(GITHUB_ENV, null);
    long deployment = insertDeployment(GITHUB_ENV, null, "QUEUED");

    assertThat(environmentMethod(GITHUB_ENV)).isEqualTo("AGENT");
    assertThat(
            jdbc.queryForObject(
                "SELECT deployment_method FROM helios_deployment WHERE id = ?",
                String.class,
                deployment))
        .isEqualTo("AGENT");
  }

  @Test
  void migration_switchesGithubEnvironmentsToAgent() throws Exception {
    insertEnvironment(GITHUB_ENV, "GITHUB");
    insertEnvironment(AGENT_ENV, "AGENT");

    runMigration();

    assertThat(environmentMethod(GITHUB_ENV)).isEqualTo("AGENT");
    assertThat(environmentMethod(AGENT_ENV)).isEqualTo("AGENT");
  }

  @Test
  void migration_marksInFlightGithubDeploymentsUnknown_andKeepsTheRest() throws Exception {
    insertEnvironment(GITHUB_ENV, "GITHUB");
    insertEnvironment(AGENT_ENV, "AGENT");
    final long waiting = insertDeployment(GITHUB_ENV, "GITHUB", "WAITING");
    final long queued = insertDeployment(GITHUB_ENV, "GITHUB", "QUEUED");
    final long running = insertDeployment(GITHUB_ENV, "GITHUB", "IN_PROGRESS");
    final long succeeded = insertDeployment(GITHUB_ENV, "GITHUB", "DEPLOYMENT_SUCCESS");
    final long agentQueued = insertDeployment(AGENT_ENV, "AGENT", "QUEUED");

    runMigration();

    assertThat(deploymentStatus(waiting)).isEqualTo("UNKNOWN");
    assertThat(deploymentStatus(queued)).isEqualTo("UNKNOWN");
    assertThat(deploymentStatus(running)).isEqualTo("UNKNOWN");
    assertThat(deploymentStatus(succeeded)).isEqualTo("DEPLOYMENT_SUCCESS");
    assertThat(deploymentStatus(agentQueued)).isEqualTo("QUEUED");
    // The deployments stay GitHub deployments for history.
    assertThat(
            jdbc.queryForObject(
                "SELECT deployment_method FROM helios_deployment WHERE id = ?",
                String.class,
                waiting))
        .isEqualTo("GITHUB");
  }

  @Test
  void migration_expiresOpenApprovalsOfGithubDeploymentsOnly() throws Exception {
    insertEnvironment(GITHUB_ENV, "GITHUB");
    insertEnvironment(AGENT_ENV, "AGENT");
    final long githubDeployment = insertDeployment(GITHUB_ENV, "GITHUB", "WAITING");
    final long agentDeployment = insertDeployment(AGENT_ENV, "AGENT", "WAITING");
    final long pending = insertApproval(githubDeployment, "alice", "PENDING");
    final long failed = insertApproval(githubDeployment, "bob", "FAILED_AT_GITHUB");
    final long approved = insertApproval(githubDeployment, "carol", "APPROVED");
    final long agentPending = insertApproval(agentDeployment, "alice", "PENDING");

    runMigration();

    assertThat(approvalState(pending)).isEqualTo("EXPIRED");
    assertThat(approvalState(failed)).isEqualTo("EXPIRED");
    assertThat(approvalState(approved)).isEqualTo("APPROVED");
    assertThat(approvalState(agentPending)).isEqualTo("PENDING");
    assertThat(
            jdbc.queryForObject(
                "SELECT responded_at IS NOT NULL AND failure_reason IS NOT NULL "
                    + "FROM deployment_approval_request WHERE id = ?",
                Boolean.class,
                pending))
        .isTrue();
  }

  private void runMigration() throws Exception {
    try (Connection connection = dataSource.getConnection()) {
      ScriptUtils.executeSqlScript(connection, new ClassPathResource(SCRIPT));
    }
  }

  private void insertEnvironment(long id, String method) {
    if (method == null) {
      jdbc.update(
          "INSERT INTO environment (id, repository_id, name, enabled, locked) "
              + "VALUES (?, ?, ?, true, false)",
          id,
          REPO,
          "env-" + id);
    } else {
      jdbc.update(
          "INSERT INTO environment (id, repository_id, name, enabled, locked, deployment_method) "
              + "VALUES (?, ?, ?, true, false, ?)",
          id,
          REPO,
          "env-" + id,
          method);
    }
  }

  private long insertDeployment(long environmentId, String method, String status) {
    String columns = "environment_id, status, triggering_user, created_at, updated_at, "
        + "status_updated_at";
    String values = "?, ?, 'alice', NOW(), NOW(), NOW()";
    if (method == null) {
      return jdbc.queryForObject(
          "INSERT INTO helios_deployment (" + columns + ") VALUES (" + values + ") RETURNING id",
          Long.class,
          environmentId,
          status);
    }
    return jdbc.queryForObject(
        "INSERT INTO helios_deployment (" + columns + ", deployment_method) VALUES (" + values
            + ", ?) RETURNING id",
        Long.class,
        environmentId,
        status,
        method);
  }

  private long insertApproval(long deploymentId, String reviewer, String state) {
    return jdbc.queryForObject(
        "INSERT INTO deployment_approval_request "
            + "(helios_deployment_id, reviewer_login, state, created_at) "
            + "VALUES (?, ?, ?, NOW()) RETURNING id",
        Long.class,
        deploymentId,
        reviewer,
        state);
  }

  private String environmentMethod(long id) {
    return jdbc.queryForObject(
        "SELECT deployment_method FROM environment WHERE id = ?", String.class, id);
  }

  private String deploymentStatus(long id) {
    return jdbc.queryForObject(
        "SELECT status FROM helios_deployment WHERE id = ?", String.class, id);
  }

  private String approvalState(long id) {
    return jdbc.queryForObject(
        "SELECT state FROM deployment_approval_request WHERE id = ?", String.class, id);
  }
}
