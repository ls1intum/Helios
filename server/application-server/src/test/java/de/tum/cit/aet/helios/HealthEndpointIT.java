package de.tum.cit.aet.helios;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;

/** The health endpoint is public, reports only the status, and unknown routes answer 404. */
class HealthEndpointIT extends HeliosIntegrationTest {

  @Test
  void healthIsUpWithoutDetails() throws Exception {
    mockMvc
        .perform(get("/api/actuator/health"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"))
        .andExpect(jsonPath("$.components").doesNotExist());
  }

  @Test
  void livenessAndReadinessProbesAreUp() throws Exception {
    mockMvc
        .perform(get("/api/actuator/health/liveness"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"));
    mockMvc
        .perform(get("/api/actuator/health/readiness"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"));
  }

  @Test
  void otherActuatorEndpointsAreNotExposed() throws Exception {
    mockMvc.perform(get("/api/actuator/env")).andExpect(status().isNotFound());
    mockMvc.perform(get("/api/actuator/beans")).andExpect(status().isNotFound());
  }

  @Test
  void unknownRouteAnswersNotFoundInsteadOfServerError() throws Exception {
    mockMvc
        .perform(get("/api/does-not-exist"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.status").value(404));
  }
}
