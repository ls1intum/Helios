package de.tum.cit.aet.helios.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.tum.cit.aet.helios.HeliosIntegrationTest;
import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

class AgentSchemaIT extends HeliosIntegrationTest {

  private static final long REPO = 1L;
  private static final long ENV = 101L;

  @Autowired private AgentRepository agentRepository;
  @Autowired private EnvironmentRepository environmentRepository;
  @Autowired private TransactionTemplate transactionTemplate;

  @BeforeEach
  void seed() {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("TRUNCATE TABLE repository CASCADE");
    jdbc.execute("TRUNCATE TABLE agent CASCADE");
    jdbc.update(
        "INSERT INTO repository (repository_id, has_issues, has_projects, has_wiki, is_archived, "
            + "is_disabled, is_private, stargazers_count, watchers_count, name_with_owner) "
            + "VALUES (?, false, false, false, false, false, false, 0, 0, ?)",
        REPO,
        "ls1intum/repo-a");
    jdbc.update(
        "INSERT INTO environment (id, repository_id, name, enabled, locked) "
            + "VALUES (?, ?, 'test-env', true, false)",
        ENV,
        REPO);
  }

  private Agent newAgent(String name) {
    Agent agent = new Agent();
    agent.setName(name);
    agent.setEnabled(true);
    return agent;
  }

  @Test
  void migration_createsAgentTables() {
    transactionTemplate.executeWithoutResult(
        s -> {
          Agent agent = newAgent("runner-1");
          agent.setTokenHash("hash");
          agent.setEnvironments(new HashSet<>(Set.of(environmentRepository.findById(ENV).get())));
          agentRepository.saveAndFlush(agent);
        });

    transactionTemplate.executeWithoutResult(
        s -> {
          Agent loaded = agentRepository.findAll().getFirst();
          assertThat(loaded.getName()).isEqualTo("runner-1");
          assertThat(loaded.getTokenHash()).isEqualTo("hash");
          assertThat(loaded.getEnrollmentTokenHash()).isNull();
          assertThat(loaded.isEnabled()).isTrue();
          assertThat(loaded.getEnvironments()).extracting(Environment::getId).containsExactly(ENV);
        });
  }

  @Test
  void agentEnvironment_environmentIsUniqueAcrossAgents() {
    transactionTemplate.executeWithoutResult(
        s -> {
          Agent a = newAgent("a");
          a.setEnvironments(new HashSet<>(Set.of(environmentRepository.findById(ENV).get())));
          agentRepository.saveAndFlush(a);
        });

    assertThatThrownBy(
            () ->
                transactionTemplate.executeWithoutResult(
                    s -> {
                      Agent b = newAgent("b");
                      b.setEnvironments(
                          new HashSet<>(Set.of(environmentRepository.findById(ENV).get())));
                      agentRepository.saveAndFlush(b);
                    }))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void environment_defaultsToGithubMethod() {
    Environment env = environmentRepository.findById(ENV).get();
    assertThat(env.getDeploymentMethod()).isEqualTo(Environment.DeploymentMethod.GITHUB);
  }
}
