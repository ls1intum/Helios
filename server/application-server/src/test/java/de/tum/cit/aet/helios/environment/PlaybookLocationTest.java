package de.tum.cit.aet.helios.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class PlaybookLocationTest {

  @Test
  void shouldAcceptBranchWithSlash() {
    Optional<PlaybookLocation> location =
        PlaybookLocation.of(
            "ls1intum/artemis-ansible",
            "feature/helios-runner-wrappers",
            "playbooks/helios-runner/artemis-tests-deploy.yml");

    assertTrue(location.isPresent());
    assertEquals("feature/helios-runner-wrappers", location.get().branch());
  }

  @Test
  void shouldBeEmptyWhenAllBlank() {
    assertTrue(PlaybookLocation.of(null, null, null).isEmpty());
    assertTrue(PlaybookLocation.of("", " ", "").isEmpty());
  }

  @Test
  void shouldRejectPartialLocation() {
    ResponseStatusException e =
        assertThrows(ResponseStatusException.class, () -> PlaybookLocation.of("a/b", "", ""));
    assertEquals(HttpStatus.BAD_REQUEST, e.getStatusCode());
  }

  @ParameterizedTest
  @CsvSource({
    "a, main, p.yml",
    "a/b/c, main, p.yml",
    "https://github.com/a/b, main, p.yml",
    "./b, main, p.yml",
    "../b, main, p.yml",
    "a/., main, p.yml",
    "a/.., main, p.yml",
    "a/b, -x, p.yml",
    "a/b, /x, p.yml",
    "a/b, a..b, p.yml",
    "a/b, main, /etc/x.yml",
    "a/b, main, ../x.yml",
    "a/b, main, a/../x.yml",
    "a/b, main, -x.yml",
    "a/b, main, x.txt",
  })
  void shouldRejectInvalid(String repository, String branch, String path) {
    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class, () -> PlaybookLocation.of(repository, branch, path));
    assertEquals(HttpStatus.BAD_REQUEST, e.getStatusCode());
  }

  @Test
  void shouldAcceptDotsInsideOwnerAndName() {
    assertTrue(PlaybookLocation.of(".github/my.repo", "main", "p.yml").isPresent());
  }

  @Test
  void htmlUrlPointsToThePlaybookOnGitHub() {
    PlaybookLocation location = PlaybookLocation.of("ls1intum/artemis-ansible", "main", "p.yml")
        .orElseThrow();

    assertEquals(
        "https://github.com/ls1intum/artemis-ansible/blob/main/p.yml", location.htmlUrl());
  }
}
