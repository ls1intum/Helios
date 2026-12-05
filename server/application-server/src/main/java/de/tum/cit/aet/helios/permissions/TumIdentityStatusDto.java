package de.tum.cit.aet.helios.permissions;

import org.springframework.lang.NonNull;

/**
 * TUM identity status of the caller.
 *
 * @param required whether agent environments require a linked TUM identity
 * @param linked whether the caller has a linked TUM identity
 * @param idpAlias Keycloak alias of the TUM identity provider, for account linking
 */
public record TumIdentityStatusDto(
    @NonNull Boolean required, @NonNull Boolean linked, @NonNull String idpAlias) {}
