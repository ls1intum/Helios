# Helios Runner Playbook Locations and Setup Guides Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Helios stores where each environment's Ansible playbook lives (project default plus per-environment override), the runner fetches and runs it from GitHub (only from the repository its config allows), and two in-app guides explain setting up a runner VM and a playbook.

**Architecture:** A `PlaybookLocation` (repository `owner/name`, branch, path) is stored on `repository_settings` (default), `environment` (override) and `helios_deployment` (snapshot taken at deploy). The poll response carries the snapshot; the Go agent checks it against its per-environment `repository` allow-list, clones/fetches the repository under `repositories_dir` and runs the playbook. The client gets a setup dialog, two guide pages and override inputs on the edit form.

**Tech Stack:** Spring Boot 4 / Java 25, Flyway, JPA; Angular 22 zoneless (signals, PrimeNG, TanStack Query, hey-api); Go 1.27 (agent).

**Spec:** `docs/superpowers/specs/2026-12-16-helios-runner-playbook-setup-design.md`

## Global Constraints

- Repository: `^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`. Branch: `^[A-Za-z0-9._/-]+$`, no `..`, not starting with `-` or `/`. Path: `^[A-Za-z0-9._/-]+\.ya?ml$`, no `..` segment, not starting with `/` or `-`. Same rules on server and agent.
- A location is all-or-nothing: all three fields set or all three empty (400 otherwise).
- Effective location = environment override if set, else project default, else none.
- Editing either level requires maintainer or above (`@EnforceAtLeastMaintainer`; client `isAtLeastMaintainer()`).
- Decision A: the agent runs a job only if the job's repository equals (case-insensitively) the environment's `repository` in `config.yaml`.
- Git credentials only via environment variables (`GIT_CONFIG_COUNT`, `GIT_CONFIG_KEY_0=http.https://github.com/.extraHeader`, `GIT_CONFIG_VALUE_0=Authorization: Basic <base64("x-access-token:"+token)>`), never argv, URLs or logs.
- UI copy: "Helios Runner", "Setup Helios Runner"; never "frontend"/"backend". Commits: conventional style, no AI attribution lines (user instruction).
- Migration number `V63`. No other schema changes.

## Review Focus

1. Branch names containing `/` (e.g. `feature/helios-runner-wrappers`) must work end to end (validation, `origin/<branch>` checkout). Pinned in Task 1 and Task 4 tests.
2. Repository case differences (`LS1Intum/Artemis-Ansible` vs config `ls1intum/artemis-ansible`) are accepted; a different repository is rejected before anything is fetched. Task 5.
3. A playbook path that is a symlink pointing outside the clone is rejected. Task 4.
4. Changing the project default while a deployment is queued does not change that deployment (snapshot). Task 2.
5. A partially filled override (e.g. only branch) is rejected with 400 rather than silently mixing levels. Task 1.

---

### Task 1: Server: playbook location storage, validation and editing

**Files:**
- Create: `server/application-server/src/main/resources/db/migration/V63__add_playbook_location.sql`
- Create: `server/application-server/src/main/java/de/tum/cit/aet/helios/environment/PlaybookLocation.java`
- Modify: `.../gitreposettings/GitRepoSettings.java`, `GitRepoSettingsDto.java`, `GitRepoSettingsService.java` (`updateGitRepoSettings`)
- Modify: `.../environment/Environment.java`, `EnvironmentDto.java`, `EnvironmentService.java` (`updateEnvironment`, around line 639)
- Modify: `.../heliosdeployment/HeliosDeployment.java` (columns only; used in Task 2)
- Test: `server/application-server/src/test/java/de/tum/cit/aet/helios/environment/PlaybookLocationTest.java`, `.../gitreposettings/GitRepoSettingsIT.java`, `.../environment/EnvironmentScopingIT.java` (or a new `EnvironmentPlaybookIT.java` beside it)

**Interfaces:**
- Produces: `record PlaybookLocation(String repository, String branch, String path)` with `static Optional<PlaybookLocation> of(String repository, String branch, String path)` (empty when all three are blank; throws `ResponseStatusException(BAD_REQUEST, <message naming the field>)` when partially set or invalid) and `String htmlUrl()` → `https://github.com/<repository>/blob/<branch>/<path>`.
- Produces: getters/setters `playbookRepository`, `playbookBranch`, `playbookPath` on `GitRepoSettings`, `Environment`, `HeliosDeployment`; `Environment#getPlaybookOverride(): Optional<PlaybookLocation>`.
- Produces: `GitRepoSettingsDto` adds `String playbookRepository, String playbookBranch, String playbookPath`; `EnvironmentDto` adds `PlaybookLocationDto playbookOverride, PlaybookLocationDto effectivePlaybook, Boolean effectivePlaybookIsDefault` where `record PlaybookLocationDto(String repository, String branch, String path, String htmlUrl)`.
- Produces: `EnvironmentService#effectivePlaybook(Environment): Optional<PlaybookLocation>`.

- [ ] **Step 1: Write the failing tests**
  - `PlaybookLocationTest`: `shouldAcceptBranchWithSlash` (`of("ls1intum/artemis-ansible","feature/helios-runner-wrappers","playbooks/helios-runner/artemis-tests-deploy.yml")` present), `shouldBeEmptyWhenAllBlank`, `shouldRejectPartialLocation` (`of("a/b", "", "")` → 400), parameterized `shouldRejectInvalid` over repository `a`, `a/b/c`, `https://github.com/a/b`; branch `-x`, `/x`, `a..b`; path `/etc/x.yml`, `../x.yml`, `a/../x.yml`, `-x.yml`, `x.txt`; `htmlUrl` equals `https://github.com/ls1intum/artemis-ansible/blob/main/p.yml`.
  - `GitRepoSettingsIT`: `shouldStoreProjectDefaultPlaybook` (PUT then GET returns the three fields); `shouldRejectPartialProjectDefault` (400); a non-maintainer PUT is refused (reuse the file's existing permission setup).
  - Environment IT: `shouldUseProjectDefaultWhenNoOverride` (`effectivePlaybookIsDefault == true`), `shouldPreferOverride` (`false`, override values), `shouldClearOverrideWhenAllEmpty`, `shouldRejectPartialOverride` (400).
- [ ] **Step 2: Run them, expect compile failures/FAIL**
  Run: `cd server && ./gradlew :application-server:test --tests '*PlaybookLocationTest' --tests '*GitRepoSettingsIT' --tests '*EnvironmentPlaybookIT'`
- [ ] **Step 3: Implement**
  - `V63`: add nullable `playbook_repository VARCHAR(200)`, `playbook_branch VARCHAR(255)`, `playbook_path VARCHAR(500)` to `repository_settings`, `environment`, `helios_deployment`.
  - Settings update: setting the default replaces all three (validated via `PlaybookLocation.of`); all-empty clears it. Keep the existing null-means-unchanged behaviour of the lock fields; for the playbook, a request that omits all three playbook keys (all null) leaves it unchanged, all three empty strings clear it.
  - Environment update: same null/empty semantics for the override, placed next to the deployment method block.
  - `EnvironmentDto.fromEnvironment` overloads need the project default: load it via `GitRepoSettingsRepository` in `EnvironmentService` where DTOs are built (the 4 call sites already pass `estimate`, add the default alongside).
- [ ] **Step 4: Run the tests, expect PASS**
- [ ] **Step 5: Commit** `feat(server): store Helios Runner playbook location as project default and environment override`

### Task 2: Server: snapshot at deploy, block without location, job payload

**Files:**
- Modify: `.../deployment/DeploymentService.java` (`validateAgentDeployRequest` ~193, deployment creation ~288)
- Modify: `.../agent/dto/JobDto.java`, `.../agent/AgentJobService.java` (`claimNext`)
- Modify: `server/application-server/openapi.yaml` (JobDto, GitRepoSettingsDto, EnvironmentDto, PlaybookLocationDto)
- Test: `.../deployment/AgentDeployIT.java`, `.../agent/AgentJobIT.java`

**Interfaces:**
- Consumes: `EnvironmentService#effectivePlaybook(Environment)`, `HeliosDeployment` playbook setters (Task 1).
- Produces: `record JobDto(Long jobId, String environmentName, String commitSha, String requestedBy, String playbookRepository, String playbookBranch, String playbookPath)` — JSON keys `playbookRepository`, `playbookBranch`, `playbookPath`, null when the row has no snapshot.

- [ ] **Step 1: Write the failing tests**
  - `AgentDeployIT`: `shouldRejectDeployWithoutPlaybook` → 409 with message `No Ansible playbook is configured for this environment. Set one in Setup Helios Runner or on the environment.`, environment not locked afterwards; `shouldSnapshotEffectivePlaybookOnDeployment` (default set, deploy, then change the default; row keeps the old values).
  - `AgentJobIT`: `poll_returnsPlaybookLocationOfTheDeployment` (insert row with the three columns; `$.playbookRepository`, `$.playbookBranch`, `$.playbookPath`).
- [ ] **Step 2: Run, expect FAIL**
- [ ] **Step 3: Implement** — check in `validateAgentDeployRequest` (before locking, like the agent check); copy the effective location onto the `HeliosDeployment` where `setDeploymentMethod` is set, only for AGENT; `claimNext` reads the row's columns.
- [ ] **Step 4: Update `openapi.yaml` by hand to match** (springdoc style as in the file), run `cd client && npm run generate:openapi`, run the server tests, expect PASS.
- [ ] **Step 5: Commit** `feat(server): snapshot the playbook location on Helios Runner deployments and send it to the agent`

### Task 3: Agent: new config format

**Files:**
- Modify: `agent/internal/config/config.go`, `agent/internal/config/config_test.go`, `agent/config.example.yaml`

**Interfaces:**
- Produces: `Config{HeliosURL, TokenFile string; PollInterval time.Duration; RepositoriesDir string /* absolute */; Environments map[string]EnvConfig; Vault *Vault}`; `EnvConfig{Repository string /* owner/name, lower-cased */; Inventory string /* relative to the clone */; InventoryGroup string; Timeout time.Duration; GitHubTokenFile string /* "" if unset */}`. `DeploymentRepository`, `AnsibleInventory`, `EnvConfig.Playbook` are removed.
- Produces: exported validators `config.ValidRepository(string) bool`, `config.ValidBranch(string) bool`, `config.ValidPlaybookPath(string) bool` implementing the Global Constraints patterns.

- [ ] **Step 1: Rewrite the tests** for the new shape: valid config round-trip; `repositories_dir` defaults to `/var/lib/helios-agent/repositories` when empty and is made absolute; per-environment `repository` required and validated; `inventory` relative and non-escaping (existing inventory tests adapted); `github_token_file` absolute when set; `TestLoad_rejectsOldFormat` — a config with `deployment_repository` fails with an error containing `deployment_repository was replaced by repositories_dir and per-environment repository`; table tests for the three validators including `feature/helios-runner-wrappers`.
- [ ] **Step 2: Run** `go test ./internal/config/` — FAIL.
- [ ] **Step 3: Implement**, keep `KnownFields` strictness; detect the old keys before strict decoding to produce the migration message.
- [ ] **Step 4: Run** `go vet ./... && go test ./internal/config/` — PASS (other packages may not compile until Task 5; that is expected only within this task's run).
- [ ] **Step 5: Commit** `feat(agent): config pins the playbook repository per environment`

### Task 4: Agent: fetch a repository per job

**Files:**
- Modify: `agent/internal/playbooks/playbooks.go`, `agent/internal/playbooks/playbooks_test.go`

**Interfaces:**
- Produces: `func Sync(ctx context.Context, baseDir, repository, branch, tokenFile string) (dir, revision string, err error)` — clones `https://github.com/<repository>.git` into `<baseDir>/<owner>/<name>` when absent (creating parents, mode 0750), otherwise `fetch --prune origin`; then `checkout --force --detach origin/<branch>`; returns the clone dir and HEAD. Token (if `tokenFile != ""`) read per call and passed only via the env vars in Global Constraints.
- Produces: `func ResolvePlaybook(dir, path string) (string, error)` — absolute path of the playbook after `filepath.EvalSymlinks`, error when outside `dir` or missing.
- Test seam: package var `remoteURL = func(repository string) string { return "https://github.com/" + repository + ".git" }` so tests point it at a local bare repository.

- [ ] **Step 1: Write the failing tests**: `TestSync_clonesThenFetches` (first call clones, second call after a new commit on the bare repo returns the new revision); `TestSync_branchWithSlash`; `TestSync_tokenOnlyInEnvironment` (fake `git` on PATH that records argv and env: argv contains no token, env has `GIT_CONFIG_VALUE_0` with the Basic header); `TestSync_rejectsInvalidRepositoryOrBranch` (nothing executed); `TestResolvePlaybook_rejectsSymlinkEscape`; `TestResolvePlaybook_rejectsMissing`. Keep the existing cancellation/failure tests, adapted.
- [ ] **Step 2: Run** `go test ./internal/playbooks/` — FAIL.
- [ ] **Step 3: Implement**; `Update` is replaced by `Sync`.
- [ ] **Step 4: Run** — PASS.
- [ ] **Step 5: Commit** `feat(agent): fetch the playbook repository named by the job`

### Task 5: Agent: loop and runner use the job's playbook

**Files:**
- Modify: `agent/internal/api/client.go` (`Job` gets `PlaybookRepository`, `PlaybookBranch`, `PlaybookPath` with the JSON keys from Task 2), `agent/internal/loop/loop.go`, `agent/internal/runner/runner.go` (`RunSpec`), tests in `loop_test.go`, `integration_test.go`, `prepare_test.go`, `runner_test.go`

**Interfaces:**
- Consumes: Task 3 config and validators, Task 4 `Sync`/`ResolvePlaybook`.
- Produces: `RunSpec{EnvironmentName, CommitSha, RepoDir, Playbook /* absolute */, Inventory /* relative to RepoDir */, Environment config.EnvConfig, Env []string, KillGrace}`; `Args()` = `[Playbook, "-i", RepoDir/Inventory, "--limit", group, "-e", "artifact_ref=…", "-e", "environment=…"]`. `Options.UpdateRepo` becomes `Options.SyncRepo func(ctx, baseDir, repository, branch, tokenFile string) (dir, revision string, err error)`.

- [ ] **Step 1: Write the failing tests** (`loop_test.go`): `TestLoop_rejectsJobWithoutPlaybook` (FAILED, log line contains `no Ansible playbook is set for this environment in Helios`, sync never called); `TestLoop_rejectsRepositoryNotAllowed` (log contains `repository "other/repo" is not allowed for <env>`, sync never called); `TestLoop_acceptsRepositoryCaseInsensitive`; `TestLoop_rejectsInvalidBranchOrPath`; `TestLoop_runsPlaybookFromJob` (fake sync returns a temp dir with the playbook; run spec's Playbook and RepoDir match; log names repository, branch and revision). Update the fake job/config helpers.
- [ ] **Step 2: Run** `go test ./...` — FAIL.
- [ ] **Step 3: Implement**: validation order allow-list → SHA → location present → repository match → branch/path patterns → sync → ResolvePlaybook → Vault (unchanged) → run. Phase reporting unchanged.
- [ ] **Step 4: Run** `go vet ./... && go test -race ./... && gofmt -l .` — PASS, gofmt prints nothing.
- [ ] **Step 5: Commit** `feat(agent): run the playbook location sent by Helios`

### Task 6: Client: override on the edit form and deploy hint

**Files:**
- Modify: `client/src/app/components/forms/environment-edit-form/environment-edit-form.component.{ts,html,spec.ts}`
- Modify: `client/src/app/components/environments/environment-actions/environment-actions.component.{ts,html,spec.ts}`, `client/src/app/components/dialogs/deploy-confirmation/deploy-confirmation.component.{ts,html}`

**Interfaces:**
- Consumes: generated `EnvironmentDto.playbookOverride`, `effectivePlaybook`, `effectivePlaybookIsDefault` (Task 2).
- Produces: route path for the playbook guide `repo/:repositoryId/environment/runner-setup/playbook` (created in Task 7; link only here).

- [ ] **Step 1: Write the failing specs**: edit form shows three inputs (`#playbook-repository`, `#playbook-branch`, `#playbook-path`) below "Deployment Method" only for maintainers; placeholders show the project default; "Use project default" clears them; submit sends all three (empty strings when cleared). Environment actions: AGENT environment without `effectivePlaybook` → Deploy disabled and a hint `No Ansible playbook configured` linking to the playbook guide.
- [ ] **Step 2: Run** `cd client && npx vitest run <spec files>` — FAIL.
- [ ] **Step 3: Implement** (signals, `@if`, no `[ngClass]`, PrimeNG inputs as used in the form).
- [ ] **Step 4: Run specs, `npm run lint`, `npx prettier --check src`** — PASS.
- [ ] **Step 5: Commit** `feat(client): playbook override on the environment and deploy hint`

### Task 7: Client: Setup Helios Runner dialog and guide pages

**Files:**
- Modify: `client/src/app/components/environments/environment-list/environment-list-view.component.{ts,html,spec.ts}` (button left of "Sync Environments")
- Create: `client/src/app/components/dialogs/runner-setup-choice/runner-setup-choice.component.{ts,html,spec.ts}`
- Create: `client/src/app/pages/runner-setup-vm/runner-setup-vm.component.{ts,html}`, `client/src/app/pages/runner-setup-playbook/runner-setup-playbook.component.{ts,html,spec.ts}`
- Modify: `client/src/app/app.routes.ts` (children of `environment`: `runner-setup/vm`, `runner-setup/playbook`, `canActivate: [maintainerGuard]` from `core/routeGuards/maintainer.guard`)

**Interfaces:**
- Consumes: settings query/mutation for `GitRepoSettingsDto` (generated, Task 2), environments query.

- [ ] **Step 1: Write the failing specs**: list view shows "Setup Helios Runner" only for maintainers and it opens the dialog; dialog buttons navigate to `runner-setup/vm` and `runner-setup/playbook`; playbook page saves the default via the settings mutation with the three fields and lists environments with "Project default"/"Override" and their effective location.
- [ ] **Step 2: Run** — FAIL.
- [ ] **Step 3: Implement.** VM guide content (numbered steps, copyable one-line commands, `<…>` placeholders) follows exactly what was done on `helios-runner-test`: system user `helios-agent` with home `/var/lib/helios-agent`; Ansible venv in `/opt/helios-agent/venv` and collections installed with `env HOME=/var/lib/helios-agent`; SSH key and `~/.ssh/config` per target server; binary to `/usr/local/bin/helios-agent`; `/etc/helios-agent/config.yaml` in the Task 3 format; systemd unit with `Environment=PATH=/opt/helios-agent/venv/bin:…`; `POST /api/agents`, first start with the enrollment token in `HELIOS_ENROLLMENT_TOKEN` (read once by `agent/cmd/helios-agent/main.go`, then removed from the environment), `PUT /api/agents/{id}/environments`; verify online. Playbook guide: variables `artifact_ref`, `environment`, `--limit <inventory_group>`; repository layout; full example playbook and `hosts` derived from `artemis-ansible` `playbooks/helios-runner/artemis-tests-deploy.yml`; what to ask the operator for (SSH access for the runner's public key, the `config.yaml` entry with the repository); then the default form and the environment table.
- [ ] **Step 4: Run specs, lint, prettier** — PASS.
- [ ] **Step 5: Commit** `feat(client): Setup Helios Runner dialog with VM and playbook guides`

### Task 8: Docs and VM handover

**Files:**
- Modify: `agent/README.md`, `docs/admin/agents.rst`, `docs/design/agent-deployment/system-design.md` (job payload, config, flow)
- Outside the repo: regenerate `~/Downloads/helios-runner-vm/config.yaml` in the new format (environment `artemis-test1.artemis.cit.tum.de`, `repository: ls1intum/artemis-ansible`, `inventory: hosts`, `inventory_group: artemistest1`, `timeout: 20m`, `github_token_file: /etc/helios-agent/github-token`) and rebuild `~/Downloads/helios-runner-vm/helios-agent` (`CGO_ENABLED=0 GOOS=linux GOARCH=amd64`, `-ldflags "-s -w -X main.version=<short sha>"`).

- [ ] **Step 1:** Update the docs to the new config keys and the Helios-side playbook location; remove `deployment_repository`/`ansible_inventory`/`playbook` mentions (`grep -rn "deployment_repository\|ansible_inventory" agent docs` returns only the migration error text).
- [ ] **Step 2:** Run the full suites: `cd server && ./gradlew :application-server:test`, `cd agent && go test -race ./...`, `cd client && npx vitest run && npm run lint`.
- [ ] **Step 3: Commit** `docs: Helios Runner playbook locations and the new agent config`
