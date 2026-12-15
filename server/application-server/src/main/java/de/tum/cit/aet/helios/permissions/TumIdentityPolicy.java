package de.tum.cit.aet.helios.permissions;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The single place that reads the TUM identity settings. Acting on agent environments (deploying,
 * cancelling, approving) requires a linked TUM identity, which users get by linking a TUM account
 * to their Helios (GitHub) login in Keycloak; the realm role {@code tum} then reaches the
 * application server as {@link #TUM_AUTHORITY}.
 */
@Component
public class TumIdentityPolicy {

  /** Keycloak realm role granted to users with a linked TUM identity. */
  public static final String TUM_REALM_ROLE = "tum";

  /** Authority derived from {@link #TUM_REALM_ROLE}. */
  public static final String TUM_AUTHORITY = "ROLE_TUM";

  private final boolean required;
  private final String idpAlias;

  public TumIdentityPolicy(
      @Value("${helios.deployment.require-tum:false}") boolean required,
      @Value("${helios.deployment.tum-idp-alias:tum}") String idpAlias) {
    this.required = required;
    this.idpAlias = idpAlias;
  }

  /** Whether agent environments require {@link #TUM_AUTHORITY}. */
  public boolean isRequired() {
    return required;
  }

  /** Alias of the TUM identity provider in Keycloak, used for account linking. */
  public String getIdpAlias() {
    return idpAlias;
  }
}
