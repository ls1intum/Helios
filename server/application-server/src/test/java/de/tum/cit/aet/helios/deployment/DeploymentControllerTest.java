package de.tum.cit.aet.helios.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;

@AutoConfigureMockMvc(addFilters = false)
@ContextConfiguration(classes = DeploymentController.class)
@WebMvcTest(DeploymentController.class)
public class DeploymentControllerTest {
  @Autowired private MockMvc mockMvc;

  @MockitoBean private DeploymentService deploymentService;

  @Autowired private ObjectMapper objectMapper;

  private DeploymentDto sampleDeployment;
  private List<DeploymentDto> deployments;
  private ActivityHistoryDto sampleActivity;

  @BeforeEach
  void setUp() {
    OffsetDateTime now = OffsetDateTime.now();

    sampleDeployment =
        new DeploymentDto(
            1L,
            null,
            "http://test.url",
            Deployment.State.PENDING,
            "http://statuses.url",
            "abc123",
            "main",
            "deploy",
            null,
            null,
            now,
            now);

    deployments = List.of(sampleDeployment);

    sampleActivity =
        new ActivityHistoryDto(
            "DEPLOYMENT",
            1L,
            null,
            "test-environment",
            Deployment.State.PENDING,
            "abc123",
            "main",
            null,
            null,
            now,
            now,
            now);
  }

  @Test
  void testGetAllDeployments() throws Exception {
    when(deploymentService.getAllDeployments()).thenReturn(deployments);
    String response =
        mockMvc
            .perform(get("/api/deployments").contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertEquals(
        objectMapper.readTree(objectMapper.writeValueAsString(deployments)),
        objectMapper.readTree(response));
  }

  @Test
  void testGetDeploymentById() throws Exception {
    when(deploymentService.getDeploymentById(1L)).thenReturn(Optional.of(sampleDeployment));

    String response =
        mockMvc
            .perform(get("/api/deployments/{id}", 1L).contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertEquals(
        objectMapper.readTree(objectMapper.writeValueAsString(sampleDeployment)),
        objectMapper.readTree(response));
  }

  @Test
  void testDeployToEnvironment() throws Exception {
    DeployRequest deployRequest = new DeployRequest(1L, "main", "sha123");

    mockMvc
        .perform(
            post("/api/deployments/deploy")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(deployRequest)))
        .andExpect(MockMvcResultMatchers.status().isOk());
  }

  @Test
  void testCancelDeployment() throws Exception {
    CancelDeploymentRequest cancelRequest = new CancelDeploymentRequest(123L, null);
    when(deploymentService.cancelDeployment(cancelRequest))
        .thenReturn("Deployment cancelled successfully");

    String response =
        mockMvc
            .perform(
                post("/api/deployments/cancel")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(cancelRequest)))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertEquals("Deployment cancelled successfully", response);
  }

  @Test
  void testGetActivityHistoryByEnvironment() throws Exception {
    List<ActivityHistoryDto> history = List.of(sampleActivity);
    when(deploymentService.getActivityHistoryByEnvironmentId(1L)).thenReturn(history);

    String response =
        mockMvc
            .perform(
                get("/api/deployments/environment/{environmentId}/activity-history", 1L)
                    .contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertEquals(
        objectMapper.readTree(objectMapper.writeValueAsString(history)),
        objectMapper.readTree(response));
  }

  @Test
  void testGetActivityHistoryByPullRequestId() throws Exception {
    List<ActivityHistoryDto> history = List.of(sampleActivity);
    when(deploymentService.getActivityHistoryByPullRequestId(1L)).thenReturn(history);

    String response =
        mockMvc
            .perform(
                get("/api/deployments/pr/{pullRequestId}/activity-history", 1L)
                    .contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertEquals(
        objectMapper.readTree(objectMapper.writeValueAsString(history)),
        objectMapper.readTree(response));
  }

  @Test
  void testGetActivityHistoryByRepositoryIdAndBranchName() throws Exception {
    List<ActivityHistoryDto> history = List.of(sampleActivity);
    when(deploymentService.getActivityHistoryByRepositoryIdAndBranchName(1L, "main"))
        .thenReturn(history);

    String response =
        mockMvc
            .perform(
                get("/api/deployments/repository/{repositoryId}/branch/activity-history", 1L)
                    .param("branch", "main")
                    .contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertEquals(
        objectMapper.readTree(objectMapper.writeValueAsString(history)),
        objectMapper.readTree(response));
  }

  @Test
  void testGetWorkflowJobStatus() throws Exception {
    WorkflowJobsResponse response = new WorkflowJobsResponse();
    response.setTotalCount(0);
    response.setJobs(List.of());

    when(deploymentService.getWorkflowJobStatus(1L)).thenReturn(response);

    String actualResponse =
        mockMvc
            .perform(
                get("/api/deployments/workflowJobStatus/{runId}", 1L)
                    .contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertEquals(
        objectMapper.readTree(objectMapper.writeValueAsString(response)),
        objectMapper.readTree(actualResponse));
  }

  @Test
  void testGetNonExistingDeployment() throws Exception {
    when(deploymentService.getDeploymentById(999L)).thenReturn(Optional.empty());

    mockMvc
        .perform(get("/api/deployments/{id}", 999L).contentType(MediaType.APPLICATION_JSON))
        .andExpect(MockMvcResultMatchers.status().isNotFound());
  }

  @Test
  void cancel_requestWithBothIds_isRejected() throws Exception {
    mockMvc
        .perform(
            post("/api/deployments/cancel")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"workflowRunId\":1,\"heliosDeploymentId\":2}"))
        .andExpect(MockMvcResultMatchers.status().isBadRequest());
  }

  @Test
  void cancel_agentDeployment_isRoutedToAgentCancel() throws Exception {
    mockMvc
        .perform(
            post("/api/deployments/cancel")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"heliosDeploymentId\":2}"))
        .andExpect(MockMvcResultMatchers.status().isOk());
    org.mockito.Mockito.verify(deploymentService).cancelAgentDeployment(2L);
  }

  @Test
  void log_returnsLinesAndTruncatedFlag() throws Exception {
    when(deploymentService.getAgentDeploymentLog(5L))
        .thenReturn(new DeploymentLogResponse(List.of("a", "b"), true));

    mockMvc
        .perform(get("/api/deployments/helios/5/log"))
        .andExpect(MockMvcResultMatchers.status().isOk())
        .andExpect(MockMvcResultMatchers.jsonPath("$.lines[1]").value("b"))
        .andExpect(MockMvcResultMatchers.jsonPath("$.truncated").value(true));
  }

  @Test
  void log_requiresWritePermission() throws Exception {
    var method = DeploymentController.class.getMethod("getAgentDeploymentLog", Long.class);

    org.junit.jupiter.api.Assertions.assertNotNull(
        method.getAnnotation(
            de.tum.cit.aet.helios.config.security.annotations.EnforceAtLeastWritePermission.class));
  }
}
