# Remove the GitHub deployment method – Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task.

**Goal:** With Helios 2.0.0 every deployment runs through the Helios Runner; Helios no longer dispatches GitHub Actions workflows to deploy.

**Architecture:** The `AGENT` path already exists. This plan deletes the `GITHUB` path (dispatch, cancel, run reconciliation, GitHub approvals, pre-deployment readiness, deploy-job timing, GitHub deployment ingestion), migrates every environment to `AGENT` and removes the method choice from the UI. Database columns stay (rollback), only their use goes.

**Tech Stack:** Spring Boot 4 / Java 25, Flyway, JPA; Angular 22 (signals, PrimeNG, TanStack Query, hey-api client); Sphinx docs.

**Spec:** decisions agreed with the user on 2026-12-22 (below). Recon of all affected code: `.superpowers/sdd/remove-github-method/recon.md`.

## Decisions (binding)

1. Every environment is kept with all its settings (type, server URL, description, enabled, locks, reviewers, history). Environments keep being synced from GitHub.
2. Flyway `V64__switch_all_environments_to_agent.sql`:
   - `UPDATE environment SET deployment_method = 'AGENT'`; column default becomes `'AGENT'`; `helios_deployment.deployment_method` default becomes `'AGENT'`.
   - Non-terminal `helios_deployment` rows with `deployment_method = 'GITHUB'` are set to status `UNKNOWN` (they would never be updated again).
   - Open (pending) `deployment_approval_request` rows of GITHUB deployments are closed with the existing state that fits best (no new state).
   - No column or table is dropped.
3. Java defaults for `Environment.deploymentMethod` and `HeliosDeployment.deploymentMethod` become `AGENT`. The enum keeps `GITHUB` only so historical rows still load; nothing creates `GITHUB` anymore. `deploymentMethod` stays in output DTOs if the client still reads it for history; it is removed from every input/update DTO.
4. The deployment method can no longer be changed: remove the selector, the update path, `rejectMethodChangeWhileDeploymentActive`, `lockIfDeploymentMethod`; the environment row lock for deployment creation stays (plain lock by id).
5. Removed server features: workflow dispatch, GitHub cancel (`workflowRunId` in cancel), `HeliosDeploymentWorkflowRunSyncService`, `OrphanHeliosDeploymentRecoveryService`, `processRunForHeliosDeployment` in the run sync, deploy-job timing from `workflow_job` webhooks (keep any `workflow_job` persistence the pipeline view needs), GitHub approvals (`ApprovalService`, `StaleApprovalSweeper`, GitHub branches in `DeploymentReviewActionService`, `approve/rejectDeploymentOnBehalfOfUser`, `reviewPendingDeployment`), `deployment-readiness` endpoint and pre-deployment workflows, `DeploymentWorkflowConfig` endpoints/service, deployment workflow / workflow branch settings, 20-minute GitHub UNKNOWN timeouts.
6. GitHub deployment ingestion stops (webhook `deployment_status` processing of deployments, REST deployment sync, `DeploymentReconciliationService`). Existing `deployment` rows stay readable for history and `LatestDeploymentUnion`. If the `deployment_status` handler is also a trigger for environment sync, keep that trigger.
7. Kept: reviewers from GitHub environment protection rules (`resolveReviewers`), Helios-native approvals, TUM check (now for every deployment), `/workflowJobStatus/{runId}` (pipeline page), workflow groups, all non-deployment GitHub sync.
8. Client: no method selector, no workflow/branch/pre-deployment fields, no "Deployment Job" configure dialog, no workflow-jobs panel or "View Workflow Run in GitHub"/"Approve on GitHub" buttons for deployments, no readiness warning, cancel only via `heliosDeploymentId`. Playbook fields always visible to whoever may edit the environment. Historical GitHub deployments may still render (read-only).
9. Docs describe only the Helios Runner; the design docs under `docs/design/agent-deployment/` get a short note that GitHub + Gateway was retired in 2.0.0 instead of a rewrite.

## Global Constraints

- Use "client" and "server" for the client/server split, never the other two terms, anywhere (code, comments, commits, docs).
- Commit messages: conventional commits (`feat(server): …`, `fix(client): …`, `docs: …`), **no AI attribution / Co-Authored-By lines**.
- Match surrounding code style and comment density; JavaDoc/JSDoc on new public members as the codebase does.
- Integration test classes are named `*IT` (repo convention).
- `server/application-server/openapi.yaml` is generated: `cd server && ./gradlew :application-server:generateOpenApiDocs`; the client models are generated: `cd client && npm run generate:openapi`. Never hand-edit either.
- Never `git checkout -- <path>` or `git stash` over uncommitted work; never push.
- Verification commands: server `cd server && ./gradlew :application-server:test` (and `./gradlew :application-server:checkstyleMain checkstyleTest spotlessCheck` or whatever lint the build defines), client `cd client && npx ng test --no-watch && npm run lint && npx prettier --check src`.

## Tasks

### Task 1: Server – environments are always AGENT
Migration V64 (decision 2), Java defaults (3), remove method switching and its locks/tests (4), `canDeployToEnvironment` without method parameter, `agentOnline`/`computeEstimate`/`findMedianDurationsByEnvironmentId` without method argument, `AgentSchemaIT` default test → asserts AGENT. Add an `*IT` test that V64 switches a GITHUB environment to AGENT and marks an in-flight GITHUB deployment UNKNOWN (or extend an existing schema IT).

### Task 2: Server – remove GitHub deploy, cancel, reconciliation and approvals
Decisions 5 and 7: delete the GitHub branch of `deployToEnvironment`, `dispatchWorkflow`, `WorkflowDispatchResult`, GitHub cancel, `canRedeploy`/`validateNoBlockingActiveDeployment` timeouts, `HeliosDeploymentWorkflowRunSyncService`, `OrphanHeliosDeploymentRecoveryService` (+ cron config), `processRunForHeliosDeployment` (+ `DeploymentFailureNotificationDecider` if unused), deploy-job timing, GitHub approvals, readiness endpoint + DTO, `DeploymentWorkflowConfig*` + its controller endpoints, deployment workflow / branch / pre-deployment settings in `EnvironmentService.updateEnvironment` and DTOs, unused repository queries. Delete or adapt the tests listed in recon. Regenerate `openapi.yaml`.

### Task 3: Server – stop ingesting GitHub deployments
Decision 6. Keep reading existing `deployment` rows. Adapt/delete `GitHubDeploymentSyncServiceTest`, `DeploymentReconciliationServiceTest`, `LatestDeploymentUnionTest` cases as needed. Regenerate `openapi.yaml` if DTOs change.

### Task 4: Client – Helios Runner only
Decision 8. Regenerate the client models first. Remove the listed components/fields/buttons, simplify `agent-deployment.ts` helpers and the deploy confirmation, adapt specs. `runner-setup-playbook` no longer shows a method column fallback "GitHub + Gateway". Lint + prettier + tests green.

### Task 5: Docs
Decision 9 for the files listed in recon (agents.rst, testserver.rst, ls1intum.rst, troubleshooting.rst, architecture.rst, design note). `sphinx` build not required; keep RST valid.

## Review Focus
- An environment created by the GitHub environment sync after the release is AGENT and deployable once a playbook and runner exist.
- A GITHUB deployment that was in progress at upgrade time does not block redeploy/unlock forever (V64 marks it UNKNOWN).
- The pending-approvals page and approvals of agent deployments still work; reviewer resolution still uses GitHub protection rules.
- The pipeline page (`workflow-run-details`) still loads workflow job status.
- Historical GitHub deployments still render in the environment card and activity history without errors.
