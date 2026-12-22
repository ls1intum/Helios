package de.tum.cit.aet.helios.permissions;

import de.tum.cit.aet.helios.auth.AuthService;
import de.tum.cit.aet.helios.github.GitHubService;
import de.tum.cit.aet.helios.github.permissions.GitHubRepositoryRoleDto;
import de.tum.cit.aet.helios.user.UserService;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RequiredArgsConstructor
@RestController
@RequestMapping("api/user-permissions")
public class UserPermissionsController {
  private final GitHubService gitHubService;
  private final UserService userService;
  private final AuthService authService;
  private final TumIdentityPolicy tumIdentityPolicy;

  @GetMapping()
  public ResponseEntity<GitHubRepositoryRoleDto> getUserPermissions() throws IOException {
    // Set the user's loggedIn as true
    userService.handleFirstLogin();

    GitHubRepositoryRoleDto permissions = gitHubService.getRepositoryRole();
    return ResponseEntity.ok(permissions);
  }

  /**
   * Reports whether the caller needs and has a linked TUM identity for agent environments, and
   * the Keycloak alias of the TUM identity provider to link one.
   */
  @GetMapping("/tum")
  public ResponseEntity<TumIdentityStatusDto> getTumIdentityStatus() {
    return ResponseEntity.ok(
        new TumIdentityStatusDto(
            tumIdentityPolicy.isRequired(),
            authService.hasRole(TumIdentityPolicy.TUM_AUTHORITY),
            tumIdentityPolicy.getIdpAlias()));
  }
}
