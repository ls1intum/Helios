package de.tum.cit.aet.helios.agent;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AgentTokenServiceTest {

  private final AgentTokenService service = new AgentTokenService();

  @Test
  void enrollmentToken_hasPrefixAndLength() {
    String token = service.newEnrollmentToken();
    assertThat(token).startsWith("enr-").hasSize(4 + 43).matches("enr-[A-Za-z0-9_-]{43}");
    assertThat(service.newEnrollmentToken()).isNotEqualTo(token);
  }

  @Test
  void agentToken_embedsAgentId() {
    String token = service.newAgentToken(42L);
    assertThat(token).startsWith("agt-42-").matches("agt-42-[A-Za-z0-9_-]{43}");
  }

  @Test
  void matches_rejectsWrongToken() {
    String token = service.newAgentToken(1L);
    String hash = service.hash(token);
    assertThat(service.matches(token, hash)).isTrue();
    assertThat(service.matches(service.newAgentToken(1L), hash)).isFalse();
    assertThat(service.matches(token, null)).isFalse();
    assertThat(service.matches(null, hash)).isFalse();
  }

  @Test
  void hash_isDeterministic() {
    assertThat(service.hash("abc")).isEqualTo(service.hash("abc")).hasSize(64);
    assertThat(service.hash("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    assertThat(service.hash("abc")).isNotEqualTo(service.hash("abd"));
  }
}
