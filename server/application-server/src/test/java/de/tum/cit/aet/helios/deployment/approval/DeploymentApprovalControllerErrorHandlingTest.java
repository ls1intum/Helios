package de.tum.cit.aet.helios.deployment.approval;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.tum.cit.aet.helios.auth.AuthService;
import de.tum.cit.aet.helios.error.GlobalExceptionHandler;
import de.tum.cit.aet.helios.user.User;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

/**
 * Verifies that {@link GlobalExceptionHandler} lets a deliberate {@link ResponseStatusException}
 * keep its status and reason on the way to the client, instead of the generic {@code Exception}
 * handler flattening it to a 500 "internal server error". This is what makes a refused approval
 * (e.g. of a deployment that was already resolved → 409) show the reviewer a real, actionable
 * message.
 */
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
@ContextConfiguration(classes = DeploymentApprovalController.class)
@WebMvcTest(DeploymentApprovalController.class)
class DeploymentApprovalControllerErrorHandlingTest {

  @Autowired private MockMvc mockMvc;

  @MockitoBean private DeploymentReviewActionService reviewActionService;
  @MockitoBean private DeploymentApprovalRequestRepository approvalRequestRepository;
  @MockitoBean private AuthService authService;

  @Test
  void conflictFromServiceReachesClientWithStatusAndReason() throws Exception {
    when(reviewActionService.approveAsCurrentUser(anyLong(), any()))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.CONFLICT,
                DeploymentReviewActionService.STARTED_THROUGH_GITHUB_MESSAGE));

    mockMvc
        .perform(post("/api/deployments/{deploymentId}/approve", 9436L))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.status").value(409))
        .andExpect(
            jsonPath("$.message")
                .value(DeploymentReviewActionService.STARTED_THROUGH_GITHUB_MESSAGE));
  }

  @Test
  void pendingApprovalsAttachRowsStoredByLoginBeforeListing() throws Exception {
    User reviewer = new User();
    reviewer.setId(10L);
    reviewer.setLogin("alice");
    when(authService.getUserFromGithubId()).thenReturn(reviewer);

    mockMvc.perform(get("/api/deployments/pending-approvals")).andExpect(status().isOk());

    InOrder order = inOrder(approvalRequestRepository);
    order.verify(approvalRequestRepository).attachUnassignedToReviewer(10L, "alice");
    order
        .verify(approvalRequestRepository)
        .findByReviewerAndState(10L, DeploymentApprovalRequest.State.PENDING);
  }

  @Test
  void unexpectedExceptionStillFallsBackToInternalServerError() throws Exception {
    when(reviewActionService.approveAsCurrentUser(anyLong(), any()))
        .thenThrow(new RuntimeException("boom"));

    mockMvc
        .perform(post("/api/deployments/{deploymentId}/approve", 9436L))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.message").value("Error: An internal server error occurred"));
  }
}
