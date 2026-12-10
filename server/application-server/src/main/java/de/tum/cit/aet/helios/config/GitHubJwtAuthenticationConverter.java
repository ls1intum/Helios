package de.tum.cit.aet.helios.config;

import de.tum.cit.aet.helios.github.GitHubService;
import de.tum.cit.aet.helios.github.permissions.GitHubRepositoryRoleDto;
import de.tum.cit.aet.helios.github.permissions.RepoPermissionType;
import de.tum.cit.aet.helios.permissions.TumIdentityPolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.convert.converter.Converter;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

@Log4j2
@RequiredArgsConstructor
@Component
public class GitHubJwtAuthenticationConverter
    implements Converter<Jwt, AbstractAuthenticationToken> {

  final String rolePrefix = "ROLE_";
  private final GitHubService gitHubService;
  private final HttpServletRequest request;

  @Value("${helios.developers:}")
  private Set<String> heliosDevelopers;

  @Override
  public AbstractAuthenticationToken convert(@NonNull Jwt jwt) {
    Collection<GrantedAuthority> authorities = new ArrayList<>();
    String username = jwt.getClaim("preferred_username");
    String githubId = jwt.getClaimAsString("github_id");
    String repositoryId = request.getHeader("X-Repository-Id");

    if (repositoryId != null) {
      try {
        authorities.addAll(getGithubRepositoryAuthorities(repositoryId, username, githubId));
      } catch (IOException e) {
        log.error("Failed to fetch GitHub repository permissions", e);
      }
    }

    if (hasRealmRole(jwt, TumIdentityPolicy.TUM_REALM_ROLE)) {
      authorities.add(new SimpleGrantedAuthority(TumIdentityPolicy.TUM_AUTHORITY));
    }

    return new JwtAuthenticationToken(jwt, authorities);
  }

  // Keycloak puts realm roles into {"realm_access": {"roles": [...]}}; anything else is ignored.
  private static boolean hasRealmRole(Jwt jwt, String role) {
    if (!(jwt.getClaims().get("realm_access") instanceof Map<?, ?> realmAccess)) {
      return false;
    }
    return realmAccess.get("roles") instanceof Collection<?> roles && roles.contains(role);
  }

  private Collection<GrantedAuthority> getGithubRepositoryAuthorities(
      String repositoryId, String username, String githubId) throws IOException {

    Collection<GrantedAuthority> authorities = new ArrayList<>();

    // Give admin role to Helios developers
    if (heliosDevelopers.contains(username)) {
      authorities.add(new SimpleGrantedAuthority(rolePrefix + RepoPermissionType.ADMIN));
      return authorities;
    }

    GitHubRepositoryRoleDto githubRepositoryRole =
        gitHubService.getRepositoryRole(repositoryId, username, githubId);

    if (githubRepositoryRole.getPermission() == RepoPermissionType.ADMIN) {
      authorities.add(new SimpleGrantedAuthority(rolePrefix + RepoPermissionType.ADMIN));
    }
    if (githubRepositoryRole.getPermission() == RepoPermissionType.WRITE
        && githubRepositoryRole.getRoleName().equals("maintain")) {
      authorities.add(new SimpleGrantedAuthority(rolePrefix + "MAINTAINER"));
    }
    if (githubRepositoryRole.getPermission() == RepoPermissionType.WRITE
        && !githubRepositoryRole.getRoleName().equals("maintain")) {
      authorities.add(new SimpleGrantedAuthority(rolePrefix + RepoPermissionType.WRITE));
    }
    if (githubRepositoryRole.getPermission() == RepoPermissionType.READ) {
      authorities.add(new SimpleGrantedAuthority(rolePrefix + RepoPermissionType.READ));
    }
    if (githubRepositoryRole.getPermission() == RepoPermissionType.NONE) {
      authorities.add(new SimpleGrantedAuthority(rolePrefix + RepoPermissionType.NONE));
    }

    return authorities;
  }
}
