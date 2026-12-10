package de.tum.cit.aet.helios.permissions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.tum.cit.aet.helios.HeliosIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.TestPropertySource;

// The alias differs from the default to prove it comes from configuration: the real Keycloak alias
// of the TUM identity provider is not necessarily the one of the example realm.
@TestPropertySource(properties = "helios.deployment.tum-idp-alias=tum-test")
class UserPermissionsTumIT extends HeliosIntegrationTest {

  @Test
  void tumEndpoint_reportsRequiredAndLinked() throws Exception {
    mockMvc
        .perform(
            get("/api/user-permissions/tum")
                .with(
                    SecurityMockMvcRequestPostProcessors.jwt()
                        .authorities(new SimpleGrantedAuthority(TumIdentityPolicy.TUM_AUTHORITY))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.required").value(true))
        .andExpect(jsonPath("$.linked").value(true))
        .andExpect(jsonPath("$.idpAlias").value("tum-test"));

    mockMvc
        .perform(get("/api/user-permissions/tum").with(SecurityMockMvcRequestPostProcessors.jwt()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.required").value(true))
        .andExpect(jsonPath("$.linked").value(false))
        .andExpect(jsonPath("$.idpAlias").value("tum-test"));
  }
}
