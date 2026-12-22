package de.tum.cit.aet.helios.deployment.approval;

import static org.assertj.core.api.Assertions.assertThat;

import io.zonky.test.db.AutoConfigureEmbeddedDatabase;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Integration test for the queries behind the pending-approvals list, run against the real Flyway
 * schema on an embedded PostgreSQL (zonky). It proves what a mocked repository cannot: the state
 * filter of the list query and attaching rows stored only by login.
 */
@DataJpaTest(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=none"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@AutoConfigureEmbeddedDatabase(
    type = AutoConfigureEmbeddedDatabase.DatabaseType.POSTGRES,
    provider = AutoConfigureEmbeddedDatabase.DatabaseProvider.DOCKER)
@Import(DeploymentApprovalRequestRepositoryIntegrationTest.CacheTestConfig.class)
class DeploymentApprovalRequestRepositoryIntegrationTest {

  /** The {@code @DataJpaTest} slice does not load cache auto-config; supply a no-op manager. */
  @TestConfiguration
  static class CacheTestConfig {
    @Bean
    CacheManager cacheManager() {
      return new ConcurrentMapCacheManager();
    }
  }

  private static final long REVIEWER_ID = 10L;

  @Autowired private DeploymentApprovalRequestRepository repository;
  @Autowired private DataSource dataSource;
  private JdbcTemplate jdbc;

  @BeforeEach
  void seed() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update(
        "INSERT INTO repository (repository_id, has_issues, has_projects, has_wiki, is_archived, "
            + "is_disabled, is_private, stargazers_count, watchers_count, name_with_owner) "
            + "VALUES (1, false, false, false, false, false, false, 0, 0, 'ls1intum/Helios')");
    jdbc.update(
        "INSERT INTO environment (id, repository_id, enabled, locked, name) "
            + "VALUES (1, 1, true, false, 'test-server')");
    jdbc.update(
        "INSERT INTO \"user\" (id, followers, following, login) VALUES (?, 0, 0, 'alice')",
        REVIEWER_ID);
    for (long id = 1; id <= 6; id++) {
      jdbc.update(
          "INSERT INTO helios_deployment (id, environment_id, created_at, status_updated_at, "
              + "updated_at, status, triggering_user) "
              + "VALUES (?, 1, now(), now(), now(), 'WAITING', 'alice')",
          id);
    }
    // 1: FAILED_AT_GITHUB, only left by GitHub deployments before 2.0.0 - not listed
    insertRequest(1, "FAILED_AT_GITHUB", "10 days");
    // 2: old PENDING - listed: Helios Runner deployments have no approval window
    insertRequest(2, "PENDING", "31 days");
    // 3: recent PENDING - listed
    insertRequest(3, "PENDING", "2 days");
    // 4: EXPIRED - not listed
    insertRequest(4, "EXPIRED", "10 days");
    // 5: APPROVED - not listed
    insertRequest(5, "APPROVED", "60 days");
    // 6: DECLINED - not listed
    insertRequest(6, "DECLINED", "60 days");
  }

  private void insertRequest(long deploymentId, String state, String age) {
    jdbc.update(
        "INSERT INTO deployment_approval_request (helios_deployment_id, reviewer_id, "
            + "reviewer_login, state, via, created_at) "
            + "VALUES (?, ?, 'alice', ?, 'IN_APP', now() - INTERVAL '"
            + age
            + "')",
        deploymentId,
        REVIEWER_ID,
        state);
  }

  @Test
  void pendingListShowsOnlyPendingRequests_regardlessOfTheirAge() {
    var visible =
        repository.findByReviewerAndState(REVIEWER_ID, DeploymentApprovalRequest.State.PENDING);

    assertThat(visible)
        .extracting(r -> r.getHeliosDeployment().getId())
        .containsExactly(3L, 2L);
  }

  @Test
  void attachesRowsWithoutReviewerToTheUserWithTheirLogin() {
    // Agent deployments store a row without a user for a reviewer who never signed in.
    for (long id = 7; id <= 8; id++) {
      jdbc.update(
          "INSERT INTO helios_deployment (id, environment_id, created_at, status_updated_at, "
              + "updated_at, status, triggering_user) "
              + "VALUES (?, 1, now(), now(), now(), 'WAITING', 'carol')",
          id);
    }
    jdbc.update(
        "INSERT INTO deployment_approval_request (helios_deployment_id, reviewer_login, state, "
            + "created_at) VALUES (7, 'Alice', 'PENDING', now())");
    jdbc.update(
        "INSERT INTO deployment_approval_request (helios_deployment_id, reviewer_login, state, "
            + "created_at) VALUES (8, 'bob', 'PENDING', now())");

    int attached = repository.attachUnassignedToReviewer(REVIEWER_ID, "alice");

    assertThat(attached).isEqualTo(1);
    assertThat(
            repository.findByReviewerAndState(
                REVIEWER_ID, DeploymentApprovalRequest.State.PENDING))
        .extracting(r -> r.getHeliosDeployment().getId())
        .containsExactlyInAnyOrder(2L, 3L, 7L);
    assertThat(
            jdbc.queryForObject(
                "SELECT reviewer_id IS NULL FROM deployment_approval_request "
                    + "WHERE helios_deployment_id = 8",
                Boolean.class))
        .isTrue();
  }
}
