package de.tum.cit.aet.helios.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.tum.cit.aet.helios.agent.Agent;
import de.tum.cit.aet.helios.agent.AgentJobService;
import de.tum.cit.aet.helios.agent.AgentRepository;
import de.tum.cit.aet.helios.auth.AuthService;
import de.tum.cit.aet.helios.branch.BranchService;
import de.tum.cit.aet.helios.deployment.approval.DeploymentApprovalRequest;
import de.tum.cit.aet.helios.deployment.approval.DeploymentApprovalRequestRepository;
import de.tum.cit.aet.helios.environment.Environment;
import de.tum.cit.aet.helios.environment.EnvironmentLockHistory;
import de.tum.cit.aet.helios.environment.EnvironmentLockHistoryRepository;
import de.tum.cit.aet.helios.environment.EnvironmentRepository;
import de.tum.cit.aet.helios.environment.EnvironmentService;
import de.tum.cit.aet.helios.environment.PlaybookLocation;
import de.tum.cit.aet.helios.filters.RepositoryContext;
import de.tum.cit.aet.helios.github.GitHubService;
import de.tum.cit.aet.helios.github.WorkflowDispatchResult;
import de.tum.cit.aet.helios.gitrepo.GitRepoRepository;
import de.tum.cit.aet.helios.gitrepo.GitRepository;
import de.tum.cit.aet.helios.heliosdeployment.DeploymentLogChunk;
import de.tum.cit.aet.helios.heliosdeployment.DeploymentLogChunkRepository;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeployment;
import de.tum.cit.aet.helios.heliosdeployment.HeliosDeploymentRepository;
import de.tum.cit.aet.helios.permissions.TumIdentityPolicy;
import de.tum.cit.aet.helios.pullrequest.PullRequestRepository;
import de.tum.cit.aet.helios.workflow.Workflow;
import de.tum.cit.aet.helios.workflow.WorkflowRun;
import de.tum.cit.aet.helios.workflow.WorkflowRunRepository;
import de.tum.cit.aet.helios.workflow.WorkflowService;
import java.io.IOException;
import java.lang.reflect.Method;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@ExtendWith(MockitoExtension.class)
public class DeploymentServiceTest {

  @InjectMocks private DeploymentService deploymentService;
  @Mock private DeploymentRepository deploymentRepository;
  @Mock private GitHubService gitHubService;
  @Mock private EnvironmentService environmentService;
  @Mock private WorkflowService workflowService;
  @Mock private AuthService authService;
  @Mock private HeliosDeploymentRepository heliosDeploymentRepository;
  @Mock private EnvironmentLockHistoryRepository lockHistoryRepository;
  @Mock private EnvironmentRepository environmentRepository;
  @Mock private BranchService branchService;
  @Mock private PullRequestRepository pullRequestRepository;
  @Mock private GitRepoRepository gitRepoRepository;
  @Mock private HeliosDeploymentWorkflowRunSyncService heliosDeploymentWorkflowRunSyncService;
  @Mock private WorkflowRunRepository workflowRunRepository;
  @Mock private AgentRepository agentRepository;
  @Mock private DeploymentApprovalRequestRepository approvalRequestRepository;
  @Mock private de.tum.cit.aet.helios.user.UserRepository userRepository;
  @Mock private DeploymentLogChunkRepository logChunkRepository;
  @Mock private TumIdentityPolicy tumIdentityPolicy;
  @Mock private TransactionTemplate transactionTemplate;

  private Deployment deployment;
  private GitRepository gitRepository;
  private Environment environment;
  private HeliosDeployment heliosDeployment;

  @BeforeEach
  public void setUp() {
    RepositoryContext.setRepositoryId("1");

    gitRepository = new GitRepository();
    gitRepository.setRepositoryId(1L);
    gitRepository.setNameWithOwner("owner/repo");

    environment = new Environment();
    environment.setId(1L);
    environment.setRepository(gitRepository);

    heliosDeployment = new HeliosDeployment();
    heliosDeployment.setId(1L);
    heliosDeployment.setEnvironment(environment);

    deployment = new Deployment();
    deployment.setId(1L);
    deployment.setRepository(gitRepository);
    deployment.setEnvironment(environment);

    // Deployments are created in a transaction holding the environment's row lock.
    lenient()
        .when(transactionTemplate.execute(any()))
        .thenAnswer(a -> a.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    lenient()
        .when(environmentRepository.lockIfDeploymentMethod(any(), any()))
        .thenAnswer(a -> Optional.of(environment));
  }

  @AfterEach
  public void tearDown() {
    RepositoryContext.clear();
  }

  @Test
  public void testGetDeploymentById() {
    when(deploymentRepository.findByIdAndRepositoryRepositoryId(1L, 1L))
        .thenReturn(Optional.of(deployment));

    Optional<DeploymentDto> result = deploymentService.getDeploymentById(1L);

    DeploymentDto deploymentDto = DeploymentDto.fromDeployment(deployment);

    assertTrue(result.isPresent());
    assertEquals(deploymentDto, result.get());

    verify(deploymentRepository, times(1)).findByIdAndRepositoryRepositoryId(1L, 1L);
  }

  @Test
  public void testGetAllDeployments() {

    when(deploymentRepository.findByRepositoryRepositoryIdOrderByCreatedAtDesc(1L))
        .thenReturn(List.of(deployment, deployment));

    List<DeploymentDto> result = deploymentService.getAllDeployments();

    DeploymentDto deploymentDto = DeploymentDto.fromDeployment(deployment);

    assertEquals(2, result.size());
    Assertions.assertIterableEquals(List.of(deploymentDto, deploymentDto), result);
  }

  @Test
  public void testGetDeploymentsByEnvironmentId() {
    when(environmentRepository.findByIdAndRepositoryRepositoryId(1L, 1L))
        .thenReturn(Optional.of(environment));
    when(deploymentRepository.findByEnvironmentIdOrderByCreatedAtDesc(1L))
        .thenReturn(List.of(deployment));

    List<DeploymentDto> result = deploymentService.getDeploymentsByEnvironmentId(1L);

    DeploymentDto deploymentDto = DeploymentDto.fromDeployment(deployment);

    assertEquals(1, result.size());
    Assertions.assertIterableEquals(List.of(deploymentDto), result);
  }

  @Test
  public void testGetLatestDeploymentByEnvironmentId() {
    when(environmentRepository.findByIdAndRepositoryRepositoryId(1L, 1L))
        .thenReturn(Optional.of(environment));
    when(deploymentRepository.findFirstByEnvironmentIdOrderByCreatedAtDesc(1L))
        .thenReturn(Optional.of(deployment));

    Optional<DeploymentDto> result = deploymentService.getLatestDeploymentByEnvironmentId(1L);

    DeploymentDto deploymentDto = DeploymentDto.fromDeployment(deployment);

    assertTrue(result.isPresent());
    assertEquals(deploymentDto, result.get());
  }

  @Test
  public void getDeploymentsByEnvironmentId_forEnvironmentInAnotherRepository_returnsEmpty() {
    // Env id from another repo → gate fails → empty (no cross-repo deployment leak).
    when(environmentRepository.findByIdAndRepositoryRepositoryId(99L, 1L))
        .thenReturn(Optional.empty());

    assertTrue(deploymentService.getDeploymentsByEnvironmentId(99L).isEmpty());
  }

  @Test
  public void testDeployWithInvalidDeployRequest() {
    DeployRequest deployRequest = mock(DeployRequest.class);
    when(deployRequest.environmentId()).thenReturn(null);
    when(deployRequest.commitSha()).thenReturn("main");

    Exception exception =
        assertThrows(
            DeploymentException.class,
            () -> {
              deploymentService.deployToEnvironment(deployRequest);
            });

    assertTrue(exception.getMessage().contains("Environment ID and commit sha must not be null"));

    when(deployRequest.environmentId()).thenReturn(1L);
    when(deployRequest.commitSha()).thenReturn(null);

    Exception exception2 =
        assertThrows(
            DeploymentException.class,
            () -> {
              deploymentService.deployToEnvironment(deployRequest);
            });

    assertTrue(exception2.getMessage().contains("Environment ID and commit sha must not be null"));
  }

  @Test
  public void testDeployToEnvironmentWithoutPermissions() {
    final DeployRequest deployRequest = new DeployRequest(1L, "main", "sha");

    when(authService.hasRole(anyString())).thenReturn(false);
    when(environmentService.getEnvironmentTypeById(1L))
        .thenReturn(Optional.of(Environment.Type.PRODUCTION));
    when(environmentRepository.findById(1L)).thenReturn(Optional.of(environment));

    Exception exception =
        assertThrows(
            SecurityException.class,
            () -> {
              deploymentService.deployToEnvironment(deployRequest);
            });

    assertTrue(
        exception.getMessage().contains("Insufficient permissions to deploy to this environment"));
  }

  @Test
  public void testDeployToEnvironmentWithoutWorkflow() {
    final DeployRequest deployRequest = new DeployRequest(1L, "main", "sha");

    when(environmentService.getEnvironmentTypeById(1L))
        .thenReturn(Optional.of(Environment.Type.PRODUCTION));
    when(authService.hasRole(anyString())).thenReturn(true);
    when(environmentRepository.findById(1L)).thenReturn(Optional.of(environment));

    Exception exception =
        assertThrows(
            NoSuchElementException.class,
            () -> {
              deploymentService.deployToEnvironment(deployRequest);
            });

    assertTrue(exception.getMessage().contains("No deployment workflow found for environment"));
  }

  @Test
  public void testDeployToEnvironment() throws Exception {
    final DeployRequest deployRequest = new DeployRequest(1L, "feature/x", "sha");

    Workflow wf = new Workflow();
    wf.setId(1L);
    wf.setFileNameWithExtension("deploy.yml");

    environment.setDeploymentWorkflow(wf);
    environment.setDeploymentWorkflowBranch("staging");

    when(environmentService.getEnvironmentTypeById(1L))
        .thenReturn(Optional.of(Environment.Type.PRODUCTION));
    when(authService.hasRole(anyString())).thenReturn(true);
    when(environmentRepository.findById(1L)).thenReturn(Optional.of(environment));
    when(heliosDeploymentRepository.saveAndFlush(any())).thenAnswer(a -> a.getArgument(0));

    deploymentService.deployToEnvironment(deployRequest);

    ArgumentCaptor<HeliosDeployment> deploymentCaptor =
        ArgumentCaptor.forClass(HeliosDeployment.class);
    verify(heliosDeploymentRepository).saveAndFlush(deploymentCaptor.capture());
    HeliosDeployment capturedDeployment = deploymentCaptor.getValue();
    assertEquals("staging", capturedDeployment.getBranchName());
    assertEquals("feature/x", capturedDeployment.getSourceBranchName());
    verify(gitHubService)
        .dispatchWorkflow(eq("owner/repo"), eq("deploy.yml"), eq("staging"), any());
  }

  @Test
  public void testDeployToEnvironmentSavesWorkflowRunIdFromDispatchResponse() throws Exception {
    final DeployRequest deployRequest = new DeployRequest(1L, "main", "sha");

    Workflow wf = new Workflow();
    wf.setId(1L);
    wf.setFileNameWithExtension("deploy.yml");

    environment.setDeploymentWorkflow(wf);

    when(environmentService.getEnvironmentTypeById(1L))
        .thenReturn(Optional.of(Environment.Type.PRODUCTION));
    when(authService.hasRole(anyString())).thenReturn(true);
    when(environmentRepository.findById(1L)).thenReturn(Optional.of(environment));
    when(heliosDeploymentRepository.saveAndFlush(any())).thenAnswer(a -> a.getArgument(0));
    when(heliosDeploymentRepository.save(any())).thenAnswer(a -> a.getArgument(0));
    when(gitHubService.dispatchWorkflow(
            org.mockito.ArgumentMatchers.eq("owner/repo"),
            org.mockito.ArgumentMatchers.eq("deploy.yml"),
            org.mockito.ArgumentMatchers.eq("main"),
            any()))
        .thenReturn(new WorkflowDispatchResult(123L, "https://api.github.com/runs/123", null));

    deploymentService.deployToEnvironment(deployRequest);

    ArgumentCaptor<HeliosDeployment> deploymentCaptor =
        ArgumentCaptor.forClass(HeliosDeployment.class);
    verify(heliosDeploymentRepository, times(2)).save(deploymentCaptor.capture());
    assertEquals(Long.valueOf(123L), deploymentCaptor.getValue().getWorkflowRunId());
  }

  // ---- AGENT deployment method ----

  private static final String VALID_SHA = "0123456789abcdef0123456789abcdef01234567";

  private void arrangeAgentEnvironment(boolean withAgent) {
    environment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    when(environmentService.getEnvironmentTypeById(1L))
        .thenReturn(Optional.of(Environment.Type.PRODUCTION));
    when(authService.hasRole(anyString())).thenReturn(true);
    when(environmentRepository.findById(1L)).thenReturn(Optional.of(environment));
    if (withAgent) {
      Agent agent = new Agent();
      agent.setEnabled(true);
      when(agentRepository.findByEnvironmentId(1L)).thenReturn(List.of(agent));
      // lenient: some tests are refused before the playbook is looked up
      lenient()
          .when(environmentService.effectivePlaybook(environment))
          .thenReturn(Optional.of(new PlaybookLocation("ls1intum/ansible", "main", "p.yml")));
    } else {
      when(agentRepository.findByEnvironmentId(1L)).thenReturn(List.of());
    }
  }

  @Test
  public void deploy_agentMethod_queuesWithoutDispatch() throws Exception {
    arrangeAgentEnvironment(true);
    when(environmentService.resolveReviewers(1L)).thenReturn(Optional.empty());
    when(heliosDeploymentRepository.saveAndFlush(any())).thenAnswer(a -> a.getArgument(0));

    deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA));

    ArgumentCaptor<HeliosDeployment> captor = ArgumentCaptor.forClass(HeliosDeployment.class);
    verify(heliosDeploymentRepository).saveAndFlush(captor.capture());
    assertEquals(HeliosDeployment.Status.QUEUED, captor.getValue().getStatus());
    assertEquals(VALID_SHA, captor.getValue().getSha());
    verify(gitHubService, never()).dispatchWorkflow(any(), any(), any(), any());
  }

  @Test
  public void deploy_methodChangedWhileWaitingForTheRowLock_isRefusedWithoutDeployment() {
    arrangeAgentEnvironment(true);
    lenient().when(environmentService.resolveReviewers(1L)).thenReturn(Optional.empty());
    when(environmentRepository.lockIfDeploymentMethod(1L, Environment.DeploymentMethod.AGENT))
        .thenReturn(Optional.empty());

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () ->
                deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA)));

    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
    verify(heliosDeploymentRepository, never()).saveAndFlush(any());
  }

  @Test
  public void deploy_agentMethod_withReviewers_createsPendingApprovalRows() throws Exception {
    arrangeAgentEnvironment(true);
    when(environmentService.resolveReviewers(1L))
        .thenReturn(
            Optional.of(
                new EnvironmentService.ReviewerResolution(
                    false, java.util.Set.of("alice"), java.util.Set.of())));
    when(heliosDeploymentRepository.saveAndFlush(any())).thenAnswer(a -> a.getArgument(0));
    when(userRepository.findByLoginIgnoreCase("alice"))
        .thenReturn(Optional.of(new de.tum.cit.aet.helios.user.User()));

    deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA));

    ArgumentCaptor<DeploymentApprovalRequest> captor =
        ArgumentCaptor.forClass(DeploymentApprovalRequest.class);
    verify(approvalRequestRepository).save(captor.capture());
    assertEquals("alice", captor.getValue().getReviewerLogin());
    assertEquals(DeploymentApprovalRequest.State.PENDING, captor.getValue().getState());
  }

  @Test
  public void deploy_agentMethod_teamOnlyReviewers_conflictsBeforeLockOrWrite() throws Exception {
    arrangeAgentEnvironment(true);
    environment.setType(Environment.Type.TEST);
    when(environmentService.resolveReviewers(1L))
        .thenReturn(
            Optional.of(
                new EnvironmentService.ReviewerResolution(
                    false, java.util.Set.of(), java.util.Set.of("core-team"))));

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () ->
                deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA)));

    assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
    verify(environmentService, never()).lockEnvironment(any());
    verify(heliosDeploymentRepository, never()).saveAndFlush(any());
  }

  @Test
  public void deploy_agentMethod_onlyReviewerIsCreatorWithSelfReviewPrevented_conflicts()
      throws Exception {
    arrangeAgentEnvironment(true);
    environment.setType(Environment.Type.TEST);
    de.tum.cit.aet.helios.user.User creator = new de.tum.cit.aet.helios.user.User();
    creator.setLogin("alice");
    when(authService.getUserFromGithubId()).thenReturn(creator);
    when(environmentService.resolveReviewers(1L))
        .thenReturn(
            Optional.of(
                new EnvironmentService.ReviewerResolution(
                    true, java.util.Set.of("alice"), java.util.Set.of())));

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () ->
                deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA)));

    assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
    verify(environmentService, never()).lockEnvironment(any());
    verify(heliosDeploymentRepository, never()).saveAndFlush(any());
  }

  @Test
  public void deploy_agentMethod_withReviewers_isWaiting() throws Exception {
    arrangeAgentEnvironment(true);
    when(environmentService.resolveReviewers(1L))
        .thenReturn(
            Optional.of(
                new EnvironmentService.ReviewerResolution(
                    false, java.util.Set.of("alice"), java.util.Set.of())));
    when(heliosDeploymentRepository.saveAndFlush(any())).thenAnswer(a -> a.getArgument(0));

    deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA));

    ArgumentCaptor<HeliosDeployment> captor = ArgumentCaptor.forClass(HeliosDeployment.class);
    verify(heliosDeploymentRepository).saveAndFlush(captor.capture());
    assertEquals(HeliosDeployment.Status.WAITING, captor.getValue().getStatus());
    verify(gitHubService, never()).dispatchWorkflow(any(), any(), any(), any());
  }

  @Test
  public void deploy_agentMethod_snapshotsThePlaybook() throws Exception {
    arrangeAgentEnvironment(true);
    when(environmentService.resolveReviewers(1L)).thenReturn(Optional.empty());
    when(heliosDeploymentRepository.saveAndFlush(any())).thenAnswer(a -> a.getArgument(0));

    deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA));

    ArgumentCaptor<HeliosDeployment> captor = ArgumentCaptor.forClass(HeliosDeployment.class);
    verify(heliosDeploymentRepository).saveAndFlush(captor.capture());
    assertEquals("ls1intum/ansible", captor.getValue().getPlaybookRepository());
    assertEquals("main", captor.getValue().getPlaybookBranch());
    assertEquals("p.yml", captor.getValue().getPlaybookPath());
    // resolved once, so the snapshot is the location that was validated
    verify(environmentService, times(1)).effectivePlaybook(environment);
  }

  @Test
  public void deploy_agentMethod_withoutPlaybook_conflictsBeforeLockOrWrite() throws Exception {
    arrangeAgentEnvironment(true);
    environment.setType(Environment.Type.TEST);
    when(environmentService.effectivePlaybook(environment)).thenReturn(Optional.empty());

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () ->
                deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA)));

    assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
    assertTrue(ex.getReason().startsWith("No Ansible playbook is configured"));
    verify(environmentService, never()).lockEnvironment(any());
    verify(heliosDeploymentRepository, never()).saveAndFlush(any());
  }

  @Test
  public void deploy_noAgentAssigned_returnsConflict() throws Exception {
    arrangeAgentEnvironment(false);

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () ->
                deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA)));

    assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
    assertTrue(ex.getReason().contains("No agent is assigned to this environment"));
    verify(heliosDeploymentRepository, never()).saveAndFlush(any());
    verify(heliosDeploymentRepository, never()).save(any());
  }

  @Test
  public void deploy_onlyDisabledAgent_returnsConflictAndDoesNotLock() throws Exception {
    arrangeAgentEnvironment(false);
    environment.setType(Environment.Type.TEST);
    Agent disabled = new Agent();
    disabled.setEnabled(false);
    when(agentRepository.findByEnvironmentId(1L)).thenReturn(List.of(disabled));

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () ->
                deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA)));

    assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
    verify(environmentService, never()).lockEnvironment(any());
    verify(heliosDeploymentRepository, never()).saveAndFlush(any());
  }

  @Test
  public void deploy_agentMethod_rejectsMalformedSha() throws Exception {
    arrangeAgentEnvironment(true);
    environment.setType(Environment.Type.TEST);

    for (String badSha : List.of("main", "ABCDEF0123456789abcdef0123456789abcdef01", "abc123")) {
      ResponseStatusException ex =
          assertThrows(
              ResponseStatusException.class,
              () -> deploymentService.deployToEnvironment(new DeployRequest(1L, "main", badSha)));
      assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
    }
    verify(environmentService, never()).lockEnvironment(any());
    verify(heliosDeploymentRepository, never()).saveAndFlush(any());
  }

  @Test
  public void deploy_githubMethod_stillDispatches() throws Exception {
    Workflow wf = new Workflow();
    wf.setId(1L);
    wf.setFileNameWithExtension("deploy.yml");
    environment.setDeploymentWorkflow(wf);
    when(environmentService.getEnvironmentTypeById(1L))
        .thenReturn(Optional.of(Environment.Type.PRODUCTION));
    when(authService.hasRole(anyString())).thenReturn(true);
    when(environmentRepository.findById(1L)).thenReturn(Optional.of(environment));
    when(heliosDeploymentRepository.saveAndFlush(any())).thenAnswer(a -> a.getArgument(0));

    deploymentService.deployToEnvironment(new DeployRequest(1L, "main", "sha"));

    verify(gitHubService).dispatchWorkflow(eq("owner/repo"), eq("deploy.yml"), eq("main"), any());
    verify(agentRepository, never()).findByEnvironmentId(any());
  }

  @Test
  public void testCanDeployWithRoleAdmin() {
    when(authService.hasRole(anyString())).thenReturn(false);
    when(authService.hasRole("ROLE_ADMIN")).thenReturn(true);

    for (Environment.Type type : Environment.Type.values()) {
      assertTrue(deploymentService.canDeployToEnvironment(type, GITHUB));
    }
  }

  @Test
  public void testCanDeployWithRoleWrite() {
    when(authService.hasRole(anyString())).thenReturn(false);
    when(authService.hasRole("ROLE_WRITE")).thenReturn(true);

    assertFalse(deploymentService.canDeployToEnvironment(Environment.Type.PRODUCTION, GITHUB));
    assertTrue(deploymentService.canDeployToEnvironment(Environment.Type.STAGING, GITHUB));
    assertTrue(deploymentService.canDeployToEnvironment(Environment.Type.TEST, GITHUB));
  }

  @Test
  public void testCanDeployWithRoleMaintainer() {
    when(authService.hasRole(anyString())).thenReturn(false);
    when(authService.hasRole("ROLE_MAINTAINER")).thenReturn(true);

    assertFalse(deploymentService.canDeployToEnvironment(Environment.Type.PRODUCTION, GITHUB));
    assertTrue(deploymentService.canDeployToEnvironment(Environment.Type.STAGING, GITHUB));
    assertTrue(deploymentService.canDeployToEnvironment(Environment.Type.TEST, GITHUB));
  }

  @Test
  public void testCanDeployWithNoRole() {
    when(authService.hasRole(anyString())).thenReturn(false);

    for (Environment.Type type : Environment.Type.values()) {
      assertFalse(deploymentService.canDeployToEnvironment(type, GITHUB));
    }
  }

  private static final Environment.DeploymentMethod GITHUB = Environment.DeploymentMethod.GITHUB;
  private static final Environment.DeploymentMethod AGENT = Environment.DeploymentMethod.AGENT;

  @Test
  public void canDeploy_agentEnv_requiresTum() {
    when(tumIdentityPolicy.isRequired()).thenReturn(true);
    when(authService.hasRole(anyString())).thenReturn(false);
    when(authService.hasRole("ROLE_ADMIN")).thenReturn(true);

    for (Environment.Type type : Environment.Type.values()) {
      assertFalse(deploymentService.canDeployToEnvironment(type, AGENT));
    }

    when(authService.hasRole(TumIdentityPolicy.TUM_AUTHORITY)).thenReturn(true);
    for (Environment.Type type : Environment.Type.values()) {
      assertTrue(deploymentService.canDeployToEnvironment(type, AGENT));
    }
  }

  @Test
  public void canDeploy_agentEnv_tumAloneIsNotEnough() {
    when(tumIdentityPolicy.isRequired()).thenReturn(true);
    when(authService.hasRole(anyString())).thenReturn(false);
    when(authService.hasRole(TumIdentityPolicy.TUM_AUTHORITY)).thenReturn(true);
    when(authService.hasRole("ROLE_WRITE")).thenReturn(true);

    assertFalse(deploymentService.canDeployToEnvironment(Environment.Type.PRODUCTION, AGENT));
    assertTrue(deploymentService.canDeployToEnvironment(Environment.Type.TEST, AGENT));
  }

  @Test
  public void canDeploy_agentEnv_flagOff_doesNotRequireTum() {
    when(tumIdentityPolicy.isRequired()).thenReturn(false);
    when(authService.hasRole(anyString())).thenReturn(false);
    when(authService.hasRole("ROLE_ADMIN")).thenReturn(true);

    assertTrue(deploymentService.canDeployToEnvironment(Environment.Type.PRODUCTION, AGENT));
  }

  @Test
  public void canDeploy_githubEnv_ignoresTum() {
    lenient().when(tumIdentityPolicy.isRequired()).thenReturn(true);
    when(authService.hasRole(anyString())).thenReturn(false);
    when(authService.hasRole("ROLE_ADMIN")).thenReturn(true);

    assertTrue(deploymentService.canDeployToEnvironment(Environment.Type.PRODUCTION, GITHUB));
    verify(authService, never()).hasRole(TumIdentityPolicy.TUM_AUTHORITY);
  }

  @Test
  public void deploy_agentMethod_withoutTum_isRefusedBeforeLocking() {
    environment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    when(environmentService.getEnvironmentTypeById(1L))
        .thenReturn(Optional.of(Environment.Type.PRODUCTION));
    when(environmentRepository.findById(1L)).thenReturn(Optional.of(environment));
    when(tumIdentityPolicy.isRequired()).thenReturn(true);
    when(authService.hasRole(anyString())).thenReturn(true);
    when(authService.hasRole(TumIdentityPolicy.TUM_AUTHORITY)).thenReturn(false);

    assertThrows(
        SecurityException.class,
        () -> deploymentService.deployToEnvironment(new DeployRequest(1L, "main", VALID_SHA)));

    verify(environmentService, never()).lockEnvironment(any());
    verify(heliosDeploymentRepository, never()).saveAndFlush(any());
  }

  @Test
  public void cancel_agentDeploymentWithoutTum_isRefused() {
    givenAgentDeployment(HeliosDeployment.Status.QUEUED);
    when(tumIdentityPolicy.isRequired()).thenReturn(true);
    when(authService.hasRole(TumIdentityPolicy.TUM_AUTHORITY)).thenReturn(false);

    assertThrows(SecurityException.class, () -> deploymentService.cancelAgentDeployment(1L));

    assertEquals(HeliosDeployment.Status.QUEUED, heliosDeployment.getStatus());
  }

  @Test
  public void testGetActivityHistoryByEnvironmentId() {
    final OffsetDateTime now = OffsetDateTime.now();

    EnvironmentLockHistory lockHistory = new EnvironmentLockHistory();
    lockHistory.setId(1L);
    lockHistory.setEnvironment(environment);

    // Set relevant dates to check correct order later on
    heliosDeployment.setCreatedAt(now.minusMinutes(1));
    heliosDeployment.setEnvironment(environment);
    deployment.setCreatedAt(now.minusMinutes(2));
    lockHistory.setLockedAt(now.minusMinutes(3));
    lockHistory.setUnlockedAt(now);

    when(environmentRepository.findByIdAndRepositoryRepositoryId(1L, 1L))
        .thenReturn(Optional.of(environment));
    when(deploymentRepository.findByEnvironmentIdOrderByCreatedAtDesc(1L))
        .thenReturn(List.of(deployment));
    when(lockHistoryRepository.findLockHistoriesByEnvironment(1L)).thenReturn(List.of(lockHistory));
    when(environmentRepository.findById(1L)).thenReturn(Optional.of(environment));
    when(heliosDeploymentRepository.findByEnvironmentAndDeploymentIdIsNull(environment))
        .thenReturn(List.of(heliosDeployment));

    List<ActivityHistoryDto> result = deploymentService.getActivityHistoryByEnvironmentId(1L);

    ActivityHistoryDto heliosDto = ActivityHistoryDto.fromHeliosDeployment(heliosDeployment);
    ActivityHistoryDto lockDto =
        ActivityHistoryDto.fromEnvironmentLockHistory("LOCK_EVENT", lockHistory);
    ActivityHistoryDto unlockDto =
        ActivityHistoryDto.fromEnvironmentLockHistory("UNLOCK_EVENT", lockHistory);
    ActivityHistoryDto deploymentDto = ActivityHistoryDto.fromDeployment(deployment);

    assertEquals(4, result.size());
    Assertions.assertIterableEquals(List.of(unlockDto, heliosDto, deploymentDto, lockDto), result);
  }

  @Test
  public void testGetActivityHistoryByPullRequestId() {
    final OffsetDateTime now = OffsetDateTime.now();

    // Set relevant dates to check correct order later on
    heliosDeployment.setCreatedAt(now.minusMinutes(1));
    heliosDeployment.setEnvironment(environment);
    deployment.setCreatedAt(now.minusMinutes(2));

    when(pullRequestRepository.findByIdAndRepositoryRepositoryId(1L, 1L))
        .thenReturn(Optional.of(mock()));
    when(deploymentRepository.findByPullRequest_IdOrderByCreatedAtDesc(1L))
        .thenReturn(List.of(deployment));
    when(heliosDeploymentRepository
        .findByPullRequest_IdAndDeploymentIdIsNullOrderByCreatedAtDesc(1L))
        .thenReturn(List.of(heliosDeployment));

    List<ActivityHistoryDto> result = deploymentService.getActivityHistoryByPullRequestId(1L);

    ActivityHistoryDto heliosDto = ActivityHistoryDto.fromHeliosDeployment(heliosDeployment);
    ActivityHistoryDto deploymentDto = ActivityHistoryDto.fromDeployment(deployment);

    assertEquals(2, result.size());
    Assertions.assertIterableEquals(List.of(heliosDto, deploymentDto), result);
  }

  @Test
  public void testGetActivityHistoryByRepositoryIdAndBranchName() {
    final OffsetDateTime now = OffsetDateTime.now();
    final Long repositoryId = 1L;
    final String branchName = "main";

    // Set relevant dates to check correct order later on
    heliosDeployment.setCreatedAt(now.minusMinutes(1));
    heliosDeployment.setEnvironment(environment);
    heliosDeployment.setBranchName(branchName);
    deployment.setCreatedAt(now.minusMinutes(2));
    deployment.setRef(branchName);

    when(deploymentRepository
        .findByRepositoryRepositoryIdAndRefOrderByCreatedAtDesc(repositoryId, branchName))
        .thenReturn(List.of(deployment));
    when(heliosDeploymentRepository
        .findByRepositoryIdAndSourceBranchNameOrderByCreatedAtDesc(repositoryId, branchName))
        .thenReturn(List.of(heliosDeployment));

    List<ActivityHistoryDto> result =
        deploymentService.getActivityHistoryByRepositoryIdAndBranchName(repositoryId, branchName);

    ActivityHistoryDto heliosDto = ActivityHistoryDto.fromHeliosDeployment(heliosDeployment);
    ActivityHistoryDto deploymentDto = ActivityHistoryDto.fromDeployment(deployment);

    assertEquals(2, result.size());
    Assertions.assertIterableEquals(List.of(heliosDto, deploymentDto), result);
  }

  @Test
  public void testGetActivityHistoryByRepositoryIdAndSourceBranchNameForLinkedDeployment() {
    final OffsetDateTime now = OffsetDateTime.now();
    final Long repositoryId = 1L;
    final String sourceBranchName = "feature/x";

    heliosDeployment.setCreatedAt(now.minusMinutes(1));
    heliosDeployment.setEnvironment(environment);
    heliosDeployment.setDeploymentId(1L);
    heliosDeployment.setBranchName("staging");
    heliosDeployment.setSourceBranchName(sourceBranchName);
    deployment.setCreatedAt(now.minusMinutes(2));
    deployment.setRef("staging");

    when(deploymentRepository
        .findByRepositoryRepositoryIdAndRefOrderByCreatedAtDesc(repositoryId, sourceBranchName))
        .thenReturn(List.of());
    when(heliosDeploymentRepository
        .findByRepositoryIdAndSourceBranchNameOrderByCreatedAtDesc(
            repositoryId, sourceBranchName))
        .thenReturn(List.of(heliosDeployment));

    List<ActivityHistoryDto> result =
        deploymentService.getActivityHistoryByRepositoryIdAndBranchName(
            repositoryId, sourceBranchName);

    assertEquals(1, result.size());
    assertEquals(sourceBranchName, result.getFirst().ref());
  }

  @Test
  public void testGetWorkflowJobStatusUsesWorkflowRunRepository() throws IOException {
    WorkflowRun workflowRun = new WorkflowRun();
    workflowRun.setId(42L);
    workflowRun.setRepository(gitRepository);

    when(workflowRunRepository.findByIdAndRepositoryRepositoryId(42L, 1L))
        .thenReturn(Optional.of(workflowRun));
    when(gitHubService.getWorkflowJobStatus("owner/repo", 42L))
        .thenReturn("{\"total_count\":0,\"jobs\":[]}");

    WorkflowJobsResponse result = deploymentService.getWorkflowJobStatus(42L);

    assertEquals(0, result.getTotalCount());
    assertTrue(result.getJobs().isEmpty());
    verify(gitHubService).getWorkflowJobStatus("owner/repo", 42L);
    verify(gitRepoRepository, never()).findById(any());
  }

  @Test
  public void testGetWorkflowJobStatusFallsBackToHeliosDeploymentRepository() throws IOException {
    GitRepository otherRepository = new GitRepository();
    otherRepository.setRepositoryId(1L);
    otherRepository.setNameWithOwner("other/repo");
    environment.setRepository(otherRepository);
    heliosDeployment.setWorkflowRunId(43L);

    when(workflowRunRepository.findByIdAndRepositoryRepositoryId(43L, 1L))
        .thenReturn(Optional.empty());
    when(heliosDeploymentRepository.findByWorkflowRunId(43L))
        .thenReturn(Optional.of(heliosDeployment));
    when(gitHubService.getWorkflowJobStatus("other/repo", 43L))
        .thenReturn("{\"total_count\":0,\"jobs\":[]}");

    WorkflowJobsResponse result = deploymentService.getWorkflowJobStatus(43L);

    assertEquals(0, result.getTotalCount());
    assertTrue(result.getJobs().isEmpty());
    verify(gitHubService).getWorkflowJobStatus("other/repo", 43L);
    verify(gitRepoRepository, never()).findById(any());
  }

  @Test
  public void testCanRedeployWithNoLatestDeployment()
      throws NoSuchMethodException,
          IllegalAccessException,
          java.lang.reflect.InvocationTargetException {
    final Method canRedeployMethod =
        DeploymentService.class.getDeclaredMethod("canRedeploy", Environment.class, long.class);
    canRedeployMethod.setAccessible(true);

    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.empty());

    assertTrue((boolean) canRedeployMethod.invoke(deploymentService, environment, 10L));
  }

  @Test
  public void testCanRedeployWithPreviousFailedDeployment()
      throws NoSuchMethodException,
          IllegalAccessException,
          java.lang.reflect.InvocationTargetException {
    final Method canRedeployMethod =
        DeploymentService.class.getDeclaredMethod("canRedeploy", Environment.class, long.class);
    canRedeployMethod.setAccessible(true);

    heliosDeployment.setStatus(HeliosDeployment.Status.FAILED);
    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.of(heliosDeployment));
    assertTrue((boolean) canRedeployMethod.invoke(deploymentService, environment, 10L));

    heliosDeployment.setStatus(HeliosDeployment.Status.IO_ERROR);
    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.of(heliosDeployment));
    assertTrue((boolean) canRedeployMethod.invoke(deploymentService, environment, 10L));

    heliosDeployment.setStatus(HeliosDeployment.Status.UNKNOWN);
    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.of(heliosDeployment));
    assertTrue((boolean) canRedeployMethod.invoke(deploymentService, environment, 10L));
  }

  @Test
  public void testCanNotRedeployWithPreviousDeploymentAndExpiredTimeout()
      throws NoSuchMethodException,
          IllegalAccessException,
          java.lang.reflect.InvocationTargetException {
    final Method canRedeployMethod =
        DeploymentService.class.getDeclaredMethod("canRedeploy", Environment.class, long.class);
    canRedeployMethod.setAccessible(true);
    heliosDeployment.setStatusUpdatedAt(OffsetDateTime.now().minusMinutes(1));

    heliosDeployment.setStatus(HeliosDeployment.Status.IN_PROGRESS);
    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.of(heliosDeployment));
    assertTrue((boolean) canRedeployMethod.invoke(deploymentService, environment, 0L));
    assertEquals(HeliosDeployment.Status.UNKNOWN, heliosDeployment.getStatus());

    heliosDeployment.setStatus(HeliosDeployment.Status.WAITING);
    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.of(heliosDeployment));
    assertTrue((boolean) canRedeployMethod.invoke(deploymentService, environment, 0L));
    assertEquals(HeliosDeployment.Status.UNKNOWN, heliosDeployment.getStatus());

    heliosDeployment.setStatus(HeliosDeployment.Status.QUEUED);
    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.of(heliosDeployment));
    assertTrue((boolean) canRedeployMethod.invoke(deploymentService, environment, 0L));
    assertEquals(HeliosDeployment.Status.UNKNOWN, heliosDeployment.getStatus());

    verify(heliosDeploymentRepository, times(3)).save(heliosDeployment);
  }

  @Test
  public void testCanNotRedeployWithPreviousDeploymentAndNotExpiredTimeout()
      throws NoSuchMethodException,
          IllegalAccessException,
          java.lang.reflect.InvocationTargetException {
    final Method canRedeployMethod =
        DeploymentService.class.getDeclaredMethod("canRedeploy", Environment.class, long.class);
    canRedeployMethod.setAccessible(true);
    heliosDeployment.setStatusUpdatedAt(OffsetDateTime.now().minusMinutes(1));

    heliosDeployment.setStatus(HeliosDeployment.Status.IN_PROGRESS);
    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.of(heliosDeployment));
    assertFalse((boolean) canRedeployMethod.invoke(deploymentService, environment, 10L));

    heliosDeployment.setStatus(HeliosDeployment.Status.WAITING);
    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.of(heliosDeployment));
    assertFalse((boolean) canRedeployMethod.invoke(deploymentService, environment, 10L));

    heliosDeployment.setStatus(HeliosDeployment.Status.QUEUED);
    when(heliosDeploymentRepository.findTopByEnvironmentOrderByCreatedAtDesc(environment))
        .thenReturn(Optional.of(heliosDeployment));
    assertFalse((boolean) canRedeployMethod.invoke(deploymentService, environment, 10L));
  }

  @Test
  public void testCancelDeploymentMarksHeliosDeploymentCancelled() throws Exception {
    heliosDeployment.setWorkflowRunId(123L);

    when(gitRepoRepository.findById(1L)).thenReturn(Optional.of(gitRepository));
    when(heliosDeploymentRepository.findByWorkflowRunId(123L))
        .thenReturn(Optional.of(heliosDeployment));

    String result = deploymentService.cancelDeployment(new CancelDeploymentRequest(123L, null));

    assertEquals("Workflow cancellation request sent successfully", result);
    assertEquals(HeliosDeployment.Status.CANCELLED, heliosDeployment.getStatus());
    verify(gitHubService).cancelWorkflowRun("owner/repo", 123L);
    verify(heliosDeploymentRepository).save(heliosDeployment);
  }

  @Test
  public void testCancelDeploymentSynchronizesTerminalStateWhenGitHubRunAlreadyCompleted()
      throws Exception {
    when(gitRepoRepository.findById(1L)).thenReturn(Optional.of(gitRepository));
    org.mockito.Mockito.doThrow(new IOException("Cannot cancel a workflow run that is completed."))
        .when(gitHubService)
        .cancelWorkflowRun("owner/repo", 123L);
    when(heliosDeploymentWorkflowRunSyncService.synchronizeTerminalStateFromWorkflowRun(
            eq("owner/repo"), eq(123L)))
        .thenReturn(true);

    String result = deploymentService.cancelDeployment(new CancelDeploymentRequest(123L, null));

    assertEquals("Workflow run already completed; deployment status synchronized from GitHub",
        result);
  }

  @Test
  public void testCancelDeploymentReturnsGithubErrorWhenSynchronizationCannotRecover()
      throws Exception {
    when(gitRepoRepository.findById(1L)).thenReturn(Optional.of(gitRepository));
    org.mockito.Mockito.doThrow(new IOException("Cannot cancel a workflow run that is completed."))
        .when(gitHubService)
        .cancelWorkflowRun("owner/repo", 123L);
    when(heliosDeploymentWorkflowRunSyncService.synchronizeTerminalStateFromWorkflowRun(
            eq("owner/repo"), eq(123L)))
        .thenReturn(false);

    DeploymentException exception =
        assertThrows(
            DeploymentException.class,
            () -> deploymentService.cancelDeployment(new CancelDeploymentRequest(123L, null)));

    assertEquals("Cannot cancel a workflow run that is completed.", exception.getMessage());
  }

  @Test
  public void testCancelDeploymentReturnsGithubErrorWithoutSyncForOtherFailures()
      throws Exception {
    when(gitRepoRepository.findById(1L)).thenReturn(Optional.of(gitRepository));
    org.mockito.Mockito.doThrow(new IOException("GitHub rate limit exceeded"))
        .when(gitHubService)
        .cancelWorkflowRun("owner/repo", 123L);

    DeploymentException exception =
        assertThrows(
            DeploymentException.class,
            () -> deploymentService.cancelDeployment(new CancelDeploymentRequest(123L, null)));

    assertEquals("GitHub rate limit exceeded", exception.getMessage());
    verify(heliosDeploymentWorkflowRunSyncService, never())
        .synchronizeTerminalStateFromWorkflowRun(anyString(), any());
  }

  private void givenAgentDeployment(HeliosDeployment.Status status) {
    environment.setType(Environment.Type.TEST);
    environment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    heliosDeployment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    heliosDeployment.setStatus(status);
    when(heliosDeploymentRepository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(heliosDeployment));
    when(authService.hasRole(anyString())).thenReturn(true);
  }

  @Test
  public void cancel_queuedAgentDeployment_cancelsImmediately() throws IOException {
    givenAgentDeployment(HeliosDeployment.Status.QUEUED);

    deploymentService.cancelAgentDeployment(1L);

    assertEquals(HeliosDeployment.Status.CANCELLED, heliosDeployment.getStatus());
    verify(heliosDeploymentRepository).save(heliosDeployment);
    verify(gitHubService, never())
        .cancelWorkflowRun(anyString(), org.mockito.ArgumentMatchers.anyLong());
  }

  @Test
  public void cancel_waitingAgentDeployment_cancelsAndArchivesPendingApprovals() {
    givenAgentDeployment(HeliosDeployment.Status.WAITING);
    DeploymentApprovalRequest pending = new DeploymentApprovalRequest();
    pending.setState(DeploymentApprovalRequest.State.PENDING);
    DeploymentApprovalRequest approved = new DeploymentApprovalRequest();
    approved.setState(DeploymentApprovalRequest.State.APPROVED);
    when(approvalRequestRepository.findByHeliosDeployment(heliosDeployment))
        .thenReturn(List.of(pending, approved));

    deploymentService.cancelAgentDeployment(1L);

    assertEquals(HeliosDeployment.Status.CANCELLED, heliosDeployment.getStatus());
    assertEquals(DeploymentApprovalRequest.State.EXPIRED, pending.getState());
    assertEquals(DeploymentApprovalRequest.State.APPROVED, approved.getState());
    verify(approvalRequestRepository).save(pending);
    verify(approvalRequestRepository, never()).save(approved);
  }

  @Test
  public void cancel_inProgressAgentDeployment_setsFlagOnly() {
    givenAgentDeployment(HeliosDeployment.Status.IN_PROGRESS);

    deploymentService.cancelAgentDeployment(1L);

    assertTrue(heliosDeployment.isCancelRequested());
    assertEquals(HeliosDeployment.Status.IN_PROGRESS, heliosDeployment.getStatus());
    verify(heliosDeploymentRepository).save(heliosDeployment);
  }

  @Test
  public void cancel_alreadyCancelRequestedAgentDeployment_succeedsAgain() {
    givenAgentDeployment(HeliosDeployment.Status.IN_PROGRESS);
    heliosDeployment.setCancelRequested(true);

    deploymentService.cancelAgentDeployment(1L);

    assertTrue(heliosDeployment.isCancelRequested());
    assertEquals(HeliosDeployment.Status.IN_PROGRESS, heliosDeployment.getStatus());
  }

  @Test
  public void cancel_terminal_returns409() {
    givenAgentDeployment(HeliosDeployment.Status.DEPLOYMENT_SUCCESS);

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class, () -> deploymentService.cancelAgentDeployment(1L));

    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
    verify(heliosDeploymentRepository, never()).save(any());
  }

  @Test
  public void cancel_githubMarkedDeploymentInAgentEnvironment_returns409() {
    // created before the environment switched to the agent method
    environment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    heliosDeployment.setStatus(HeliosDeployment.Status.QUEUED);
    when(heliosDeploymentRepository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(heliosDeployment));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class, () -> deploymentService.cancelAgentDeployment(1L));

    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
    assertEquals(HeliosDeployment.Status.QUEUED, heliosDeployment.getStatus());
  }

  @Test
  public void cancel_withoutDeployPermission_isRefused() {
    environment.setType(Environment.Type.PRODUCTION);
    environment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    heliosDeployment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    heliosDeployment.setStatus(HeliosDeployment.Status.QUEUED);
    when(heliosDeploymentRepository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(heliosDeployment));
    when(authService.hasRole(anyString())).thenReturn(false);

    assertThrows(SecurityException.class, () -> deploymentService.cancelAgentDeployment(1L));

    assertEquals(HeliosDeployment.Status.QUEUED, heliosDeployment.getStatus());
  }

  @Test
  public void cancel_deploymentOfAnotherRepository_returns404() {
    heliosDeployment.setStatus(HeliosDeployment.Status.QUEUED);
    when(heliosDeploymentRepository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(heliosDeployment));
    gitRepository.setRepositoryId(2L);

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class, () -> deploymentService.cancelAgentDeployment(1L));

    assertEquals(HttpStatus.NOT_FOUND, e.getStatusCode());
    assertEquals(HeliosDeployment.Status.QUEUED, heliosDeployment.getStatus());
  }

  @Test
  public void cancel_githubDeployment_returns409() {
    environment.setType(Environment.Type.TEST);
    heliosDeployment.setStatus(HeliosDeployment.Status.QUEUED);
    when(heliosDeploymentRepository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(heliosDeployment));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class, () -> deploymentService.cancelAgentDeployment(1L));

    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
    assertEquals(HeliosDeployment.Status.QUEUED, heliosDeployment.getStatus());
    verify(heliosDeploymentRepository, never()).save(any());
  }

  @Test
  public void cancel_requestWithBothIds_isRejected() {
    var validator =
        jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator();

    assertFalse(validator.validate(new CancelDeploymentRequest(1L, 2L)).isEmpty());
    assertFalse(validator.validate(new CancelDeploymentRequest(null, null)).isEmpty());
    assertTrue(validator.validate(new CancelDeploymentRequest(1L, null)).isEmpty());
    assertTrue(validator.validate(new CancelDeploymentRequest(null, 2L)).isEmpty());
  }

  private DeploymentLogChunk chunk(int seq, String text) {
    DeploymentLogChunk c = new DeploymentLogChunk();
    c.setSeq(seq);
    c.setText(text);
    return c;
  }

  @Test
  public void log_returnsChunksInOrder() {
    environment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    heliosDeployment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    when(heliosDeploymentRepository.findById(1L)).thenReturn(Optional.of(heliosDeployment));
    when(logChunkRepository.findByDeploymentIdOrderBySeq(1L))
        .thenReturn(List.of(chunk(0, "first"), chunk(1, "second")));

    DeploymentLogResponse log = deploymentService.getAgentDeploymentLog(1L);

    assertEquals(List.of("first", "second"), log.lines());
    assertFalse(log.truncated());
  }

  @Test
  public void log_reportsTruncationWhenMarkerPresent() {
    environment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    heliosDeployment.setDeploymentMethod(Environment.DeploymentMethod.AGENT);
    when(heliosDeploymentRepository.findById(1L)).thenReturn(Optional.of(heliosDeployment));
    when(logChunkRepository.findByDeploymentIdOrderBySeq(1L))
        .thenReturn(
            List.of(chunk(0, "first"), chunk(1, AgentJobService.TRUNCATION_MARKER)));

    assertTrue(deploymentService.getAgentDeploymentLog(1L).truncated());
  }

  @Test
  public void log_ofAnotherRepository_returns404() {
    gitRepository.setRepositoryId(2L);
    when(heliosDeploymentRepository.findById(1L)).thenReturn(Optional.of(heliosDeployment));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class, () -> deploymentService.getAgentDeploymentLog(1L));

    assertEquals(HttpStatus.NOT_FOUND, e.getStatusCode());
    verify(logChunkRepository, never()).findByDeploymentIdOrderBySeq(any());
  }

  @Test
  public void log_ofGithubDeployment_returns404() {
    environment.setDeploymentMethod(Environment.DeploymentMethod.GITHUB);
    when(heliosDeploymentRepository.findById(1L)).thenReturn(Optional.of(heliosDeployment));

    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class, () -> deploymentService.getAgentDeploymentLog(1L));

    assertEquals(HttpStatus.NOT_FOUND, e.getStatusCode());
    verify(logChunkRepository, never()).findByDeploymentIdOrderBySeq(any());
  }
}
