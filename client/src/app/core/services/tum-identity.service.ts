import { computed, inject, Injectable } from '@angular/core';
import { getTumIdentityStatusOptions } from '@app/core/modules/openapi/@tanstack/angular-query-experimental.gen';
import { KeycloakService } from '@app/core/services/keycloak/keycloak.service';
import { injectQuery } from '@tanstack/angular-query-experimental';

/**
 * Whether the current user needs and has a linked TUM identity, which the Helios server requires
 * to deploy to agent environments. Users log in with GitHub and link a TUM account in Keycloak.
 */
@Injectable({
  providedIn: 'root',
})
export class TumIdentityService {
  private keycloakService = inject(KeycloakService);

  private statusQuery = injectQuery(() => ({
    ...getTumIdentityStatusOptions(),
    enabled: this.keycloakService.isLoggedIn(),
    staleTime: 60_000,
  }));

  readonly status = computed(() => this.statusQuery.data());

  /** True when agent environments require a TUM identity and the user has not linked one yet. */
  readonly linkRequired = computed(() => {
    const status = this.status();
    return !!status && status.required && !status.linked;
  });

  /** Redirects to Keycloak to link a TUM account to the current user. */
  link() {
    const status = this.status();
    if (status) {
      return this.keycloakService.linkIdentityProvider(status.idpAlias);
    }
    return undefined;
  }
}
