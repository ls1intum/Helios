package de.tum.cit.aet.helios.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import de.tum.cit.aet.helios.github.GitHubService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class GitHubJwtAuthenticationConverterTest {

  @Mock private GitHubService gitHubService;
  @Mock private HttpServletRequest request;

  private GitHubJwtAuthenticationConverter converter;

  @BeforeEach
  void setUp() {
    converter = new GitHubJwtAuthenticationConverter(gitHubService, request);
    ReflectionTestUtils.setField(converter, "heliosDevelopers", Set.of());
    // No repository header: only token-derived authorities are added.
    when(request.getHeader("X-Repository-Id")).thenReturn(null);
  }

  private static Jwt jwt(Map<String, Object> claims) {
    Jwt.Builder builder =
        Jwt.withTokenValue("token")
            .header("alg", "none")
            .issuedAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(60))
            .claim("preferred_username", "octocat")
            .claim("github_id", "1");
    claims.forEach(builder::claim);
    return builder.build();
  }

  private static boolean hasTum(AbstractAuthenticationToken token) {
    return token.getAuthorities().stream().anyMatch(a -> "ROLE_TUM".equals(a.getAuthority()));
  }

  @Test
  void convert_realmRoleTum_addsRoleTum() {
    AbstractAuthenticationToken token =
        converter.convert(
            jwt(Map.of("realm_access", Map.of("roles", List.of("offline_access", "tum")))));

    assertTrue(hasTum(token));
  }

  @Test
  void convert_withoutTumRole_noRoleTum() {
    assertFalse(
        hasTum(
            converter.convert(
                jwt(Map.of("realm_access", Map.of("roles", List.of("offline_access")))))));
    // Tokens without realm_access at all (e.g. machine tokens) never get the role either.
    assertFalse(hasTum(converter.convert(jwt(Map.of()))));
    // A malformed claim must not break authentication.
    assertFalse(hasTum(converter.convert(jwt(Map.of("realm_access", "tum")))));
  }
}
