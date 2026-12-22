# Helios Agent Deployment — System Design

> **Note:** This is a historical design document. The *GitHub + Gateway* deployment method it compares against was retired in Helios 2.0.0; the Helios Runner is now the only deployment method.

| | |
|---|---|
| **Document** | System Design |
| **Feature** | Deployment through internal agents (*Helios Runner*) |
| **Version** | 1.2 — draft for review |
| **Date** | 2026-12-04 |
| **Owner** | Stephan Krusche (AET, Technical University of Munich) |
| **Companion** | [Requirements](requirements.md) — `FR-n` / `NFR-…` refer to it |

---

## 1. Overview

Helios already knows environments, locks, required reviewers, deployment history and a user interface for all of it. Today the last step of a deployment is a call to GitHub that dispatches a workflow. This design adds a second method, **Helios Runner**, for environments that choose it: the last step becomes a **job queue inside Helios**. An **agent** in the AET VPN polls the queue, updates its clone of the **playbook repository**, obtains a short-lived **Vault token**, runs the environment's Ansible playbook over SSH and reports status and log back. Deploying additionally requires a **linked TUM identity**.

A maintainer chooses the method **per environment** (*GitHub + Gateway* or *Helios Runner*). Both exist for the MVP; the long-term goal is to retire the GitHub method.

The change stays small: one new Java package (`agent`) and a few changed classes in Helios; one new Go program; no new infrastructure.

### Key decisions

| # | Decision | Why (alternative) |
|---|---|---|
| D1 | **Pull model:** agents poll Helios over outbound HTTPS and open no port. | The most privileged component becomes the least reachable one. (Push needs inbound ports on agent hosts.) |
| D2 | **`HeliosDeployment` is the job queue.** A queued deployment *is* the job. | Locks, history, approvals and UI already work on it; no second source of truth. (Separate queue or broker.) |
| D3 | **The job carries the playbook location (repository, branch, path) set in Helios; the agent's local config is the allow-list** (environment → one repository). | A compromised Helios can only run playbooks from the repository the agent owner approved (NFR-S-3). Revisit: see `docs/superpowers/specs/2026-12-16-helios-runner-playbook-setup-design.md`. (Job carries a command; playbook fixed in the agent config.) |
| D4 | **TUM step-up:** people keep logging in with GitHub; deploying also needs a linked TUM identity. | A stolen GitHub token is useless for deploying (NFR-S-6); external contributors can still browse Helios. (TUM-only login.) |
| D5 | **Separate agents for production and test/staging**, each with its own SSH keys and Vault identity. | A compromised test agent cannot reach production (NFR-S-4). |
| D6 | **Short polling** every 5 s. | Deployments take minutes; no held connections or proxy tuning. (Long polling, WebSocket.) |
| D7 | **Approvals are Helios-native** for agent environments. | There is no GitHub workflow run to approve; today's approval is a GitHub API call. |
| D8 | **Playbooks live in a separate playbook repository**, cloned by the agent and updated before every job. | Developers who can push to an application cannot change how it is deployed (FR-9). (Playbooks inside the application repository.) |
| D9 | **Ansible reads secrets from Vault itself; the agent only supplies a short-lived token.** | The Artemis playbooks already use Ansible's `hashi_vault` lookup. The agent never sees a secret value, so no secret files or log masking are needed (FR-10). (Agent reads and forwards secrets.) |
| D10 | **Two methods side by side, chosen per environment by a maintainer.** | Environments migrate one at a time and can move back (FR-1, NFR-M-3). |
| D11 | **Kept out of the first release:** signed jobs, per-job containers, parallel jobs. | They harden against a *compromised Helios*, which D3 already bounds; they can be added later without changing the architecture. |

---

## 2. Architecture

### 2.1 Components

![Component diagram](diagrams/02-components.svg)

*Figure 1 — Components and interfaces.*

| Component | Responsibility | |
|---|---|---|
| **Helios Client** (Angular) | Deploy button with TUM state, deployment-method setting, agent-offline tag, live log, approvals. | changed |
| **Deployment / Approval Service** | Validate and queue a deployment (`WAITING` or `QUEUED`), cancel, record approvals inside Helios. | changed |
| **Agent API** and **Agent Job Service** | Register, poll, status, log under `/api/agent/**` with their own authentication; exclusive claim, log storage, silence timeout. | new |
| **Agent Admin API** | Create, list, enable/disable agents, assign environments (`/api/agents`). | new |
| **Keycloak** | Brokers GitHub (existing) and TUM (new) logins; issues the `tum` realm role. | configuration |
| **helios-agent** | Poll, validate, update playbook repository, get Vault token, run `ansible-playbook`, stream output, report. | new |
| **Deployment repository**, **AET Vault**, **Ansible** | Playbooks and inventory; secrets; execution against the VMs. | existing |

The agent API sits under `/api` so the existing reverse-proxy route to the application server carries it unchanged.

### 2.2 Network zones

![Deployment diagram](diagrams/03-deployment.svg)

*Figure 2 — Nodes and network zones (target state).*

- **AET VPN:** the Helios VM (reverse proxy, client, server, Keycloak, PostgreSQL), the agent hosts, AET Vault and the target VMs. Agents call Helios, Vault and the VMs inside this VPN.
- **LRZ VPN (eduVPN):** where users connect from; in the target state their only way to Helios.
- **Internet:** no inbound access, with one exception — the **GitHub webhook endpoint** (`POST /github`), which GitHub calls. Outbound only: Helios to GitHub, Keycloak to TUM, agent hosts to GitHub (playbook repository, artifacts).

**Today** the Helios VM is also reachable from the internet through the reverse proxy; removing that is a separate infrastructure change. The feature works in both states because the agent API is token-protected and agents reach Helios inside the AET VPN either way (risk R-4). The application contains **no IP allow-lists**; the VPNs are the boundary. The existing status push of deployed applications (`POST /api/environments/status/**`) is unchanged.

---

## 3. Data model

![Domain model](diagrams/04-domain-model.svg)

*Figure 3 — New and changed classes.*

| Class | Change |
|---|---|
| `Environment` | New `deploymentMethod` (`GITHUB` default, `AGENT`); column `deployment_method NOT NULL DEFAULT 'GITHUB'`; editable by maintainers through the existing environment update. |
| `Agent` | **New:** `name` (unique), `enabled`, `lastSeenAt`, `enrollmentTokenHash`, `tokenHash`. Global. Environments are assigned through `agent_environment` with a **unique** `environment_id`: at most one agent per environment. |
| `HeliosDeployment` | New `agent` (nullable) and `cancelRequested`. |
| `DeploymentLogChunk` | **New:** `seq`, `text`, `createdAt`; append-only, capped. |
| `DeploymentApprovalRequest` | Unchanged; reused for approvals in Helios. |

---

## 4. Lifecycle and behaviour

### 4.1 States

![State machine](diagrams/05-deployment-states.svg)

*Figure 4 — States of a deployment on an `AGENT` environment.*

The values are the existing `HeliosDeployment.Status` values, so history and stepper views keep working. `WAITING` (reviewers required) is not claimable. A user can cancel `WAITING`/`QUEUED` immediately. The agent moves `IN_PROGRESS` to a terminal state; Helios sets `FAILED` if the agent goes silent.

### 4.2 Deploying

![Deploy sequence](diagrams/06-seq-deploy.svg)

*Figure 5 — Deploying a commit through an agent.*

**In Helios** (`POST /api/deployments/deploy`, `AGENT` environment): validate the request (SHA matches `^[0-9a-f]{40}$`; the environment or the project has a playbook location, otherwise the request is refused); check repository role **and** `ROLE_TUM`; lock the environment; check that an **enabled agent** serves it, otherwise `409` *before* any row is written; create the `HeliosDeployment` as `WAITING` (reviewers required, one pending approval per reviewer) or `QUEUED`.

**Claiming.** `POST /api/agent/poll` selects the oldest `QUEUED` deployment of the agent's environments with `SELECT … FOR UPDATE SKIP LOCKED`, sets `IN_PROGRESS` and stores the agent in one transaction, so two polls never get the same job (FR-6).

**Preparing a run** (the agent, after validating the job against its local config):

1. check that the job's playbook repository equals the environment's configured `repository`, then clone it into `repositories_dir/<owner>/<name>` if needed, `git fetch`, check out `origin/<branch>` detached (branch from the job) and log the revision;
2. log in to Vault with the agent's machine identity to obtain a short-lived token;
3. run the playbook with the clone as working directory and the token in the process environment;
4. revoke the token when the run ends, also after timeout or cancellation.

A failure in step 1 or 2 ends the job as `FAILED` with the reason in the log; nothing is executed (FR-9, FR-10).

### 4.3 Enrollment, cancellation and failures

**Enrollment.** A Helios admin creates the agent and passes the one-time enrollment token to whoever installs it. The agent exchanges it for its own token and stores it in a file readable only by its owner. Disabling the agent invalidates its token on the next request (FR-5).

**Cancellation.** `WAITING`/`QUEUED`: Helios sets `CANCELLED` at once. `IN_PROGRESS`: Helios sets `cancelRequested`; the agent sees it in the answer to its next log or status call, terminates the playbook's process group and reports `CANCELLED`. Terminal: `409` (FR-12).

| Situation | Behaviour |
|---|---|
| Agent down | Jobs stay `QUEUED`; the UI shows the agent as offline (no contact within `helios.agent.offline-after`). |
| Agent dies mid-job | After `helios.agent.silent-after` Helios sets `FAILED` and the environment is free again (FR-13). |
| Helios down | No new jobs; a running job finishes; the agent buffers status and log and re-sends with back-off. |
| Playbook fails or hangs | Non-zero exit → `FAILED`, output kept; the timeout kills the process group → `FAILED`. |
| Artifact missing on GitHub | The playbook fails before touching the VM. |
| Repository update or Vault login fails | `FAILED` before anything runs; reason in the log. |
| Duplicate terminal status | Same status: `200`, no effect. Different status after completion: `409`. |
| Report on a job the agent does not own | `404`, no state change. |
| Revoked token / disabled agent | `401` on the next call. |
| Existing hourly recovery of orphaned deployments | Excluded for `AGENT` environments; only the silence timeout applies. |

---

## 5. Interfaces

JSON over HTTPS; errors use the standard Spring error body.

### 5.1 Agent API (`/api/agent/**`)

Authentication: `Authorization: Bearer agt-<id>-<secret>`, except `register`. Every authenticated call updates `Agent.lastSeenAt` (written at most once per 30 s).

| Call | Request | Responses |
|---|---|---|
| `POST /register` | `{ "enrollmentToken": "enr-…" }` | `200 { "agentToken", "agentName" }`; `401` unknown or used |
| `POST /poll` | — | `204` no job; `200 { "jobId", "environmentName", "commitSha", "requestedBy", "playbookRepository", "playbookBranch", "playbookPath" }` (job is now `IN_PROGRESS`, owned by the caller); `401` |
| `POST /jobs/{id}/status` | `{ "status": "DEPLOYMENT_SUCCESS" \| "FAILED" \| "CANCELLED" }` | `200 { "cancelRequested" }`; `400` other status; `404` not owned; `409` different terminal status |
| `POST /jobs/{id}/log` | `{ "lines": [...], "phase": "RUNNING" }`, ≤ 64 KiB; an empty list is a **heartbeat**. `phase` is sent once the playbook runs: the first such request starts the DEPLOYMENT step (claiming the job starts PRE-DEPLOYMENT) | `200 { "cancelRequested" }`; `404`; `413` too large |

The stored log is capped at 5 MiB per deployment, then truncated with a marker line. While a job runs the agent does not poll: log and status calls count as contact, and the agent sends an empty log request (heartbeat) if 5 s pass without output. Helios then also refreshes the deployment's `statusUpdatedAt` (written at most once per 30 s), so Helios's existing 20-minute staleness rule does not mark a long, quiet deployment `UNKNOWN`. Since a cancel reaches the agent only in the answer to a log request, it takes effect within about 5 s plus the playbook's stop grace period (10 s between `SIGTERM` and `SIGKILL`); meanwhile the latest deployment carries `cancelRequested: true` and the UI shows *Cancelling…*.

### 5.2 Administration API (`/api/agents`, repository admin)

| Call | Request → response |
|---|---|
| `POST /api/agents` | `{ "name", "environmentIds" }` → `201 { "id", "name", "enrollmentToken" }` (shown only here); `400` foreign environment; `409` environment already served |
| `GET /api/agents` | → `[ { id, name, enabled, lastSeenAt, online, environmentIds } ]` |
| `PUT /api/agents/{id}/enabled` | `{ "enabled" }` → `200` |
| `PUT /api/agents/{id}/environments` | `{ "environmentIds" }` → `200`; errors as create |

### 5.3 Changes to the existing API

| Endpoint | Change |
|---|---|
| `PUT /api/environments/{id}` | May contain `deploymentMethod`; maintainer role as before. |
| `GET /api/environments…` | Gains `deploymentMethod` and `agentOnline` (`null` for `GITHUB`). |
| `POST /api/deployments/deploy` | Request unchanged. New outcomes for `AGENT` environments: `403` without TUM identity, `409` without enabled agent, `400` malformed SHA. |
| `POST /api/deployments/{id}/approve` / `decline` | Same contract; for agent deployments the decision is recorded in Helios, no GitHub call. |
| `POST /api/deployments/cancel` | Body is `{ "workflowRunId" }` **or** `{ "heliosDeploymentId" }`. |
| `GET /api/deployments/helios/{id}/log` | **New.** `{ "lines", "truncated" }`; requires at least write permission (playbook output can contain infrastructure details, so it is not public like most `GET`s). |
| `GET /api/user-permissions/tum` | **New.** `{ "required", "linked", "idpAlias" }` — drives the deploy button and the link action. |

---

## 6. Security

### 6.1 Authorization

| Action | Required |
|---|---|
| Deploy to a test/staging `AGENT` environment | Repository role write, maintain or admin **and** `ROLE_TUM`. |
| Deploy to a production `AGENT` environment | Repository role admin **and** `ROLE_TUM`; plus reviewer approval if configured. |
| Approve or decline | Eligible reviewer (explicit user; not the requester if self-review is prevented) **and** `ROLE_TUM`. |
| Cancel; read the log | Same as deploying; at least write permission. |
| Manage agents | Repository admin. |
| Change the deployment method | Maintainer or higher. |
| Agent calls | Valid, enabled agent token; only its own environments. |

### 6.2 TUM identity

Keycloak has an OpenID Connect identity provider for TUM (alias configurable, default `tum`). A *hardcoded role* mapper assigns the realm role `tum` to users who authenticate through it; the role appears in the access token and Helios maps it to `ROLE_TUM`. The GitHub repository role is still looked up per request. Both must be present, and the check is made in the Helios server (FR-3). Machine accounts never hold `ROLE_TUM`.

**Linking.** A user logged in with GitHub clicks *Link TUM account*; the client starts Keycloak's `idp_link` action, which attaches the TUM identity to the **existing** Keycloak user, then refreshes the token.

**To verify first** (start of the TUM task): Keycloak 26.8.1 provides `idp_link`, but whether the hardcoded-role mapper grants the role to an already existing user at link time is not documented. **Fallback:** Helios derives `ROLE_TUM` from the user's federated identities through the Keycloak Admin API (cached 60 s); only the JWT converter changes.

### 6.3 Tokens

Enrollment token `enr-` + 256 random bits, single use. Agent token `agt-<agentId>-` + 256 random bits, valid until the agent is disabled or re-created. Both are stored as SHA-256 hashes and compared in constant time; the agent token's plaintext exists only in the agent's token file (mode `0600`). The `<agentId>` prefix avoids scanning.

### 6.4 Vault

Playbooks read their secrets with Ansible's `hashi_vault` lookup, as the Artemis playbooks do today (KV version 2, token authentication configured in the repository's `ansible.cfg`). People currently log in to Vault with OIDC; an agent needs a non-interactive identity, so each agent has an **AppRole** (AET Vault has it enabled and documents it for machines; see R-3) whose policy allows reading only its tier — for example `artemis/data/test/*` for the test/staging agent and `artemis/data/production/*` for the production agent. Per job the agent logs in, passes `VAULT_ADDR` and `VAULT_TOKEN` to `ansible-playbook` in the process environment, and revokes the token afterwards; the AppRole's token TTL must exceed the longest job timeout. Which secrets a playbook reads is decided by the playbook repository, never by the job. Helios sees nothing of this.

### 6.5 What an attacker obtains

| Compromised | Result |
|---|---|
| A **GitHub token or account** | Cannot deploy: no TUM role (NFR-S-6). |
| **Helios** (server or database) | Can queue deployments of any commit to environments that agents serve and read logs. Cannot run other playbooks or commands, obtain SSH keys or secrets, or use agent tokens (only hashes are stored). |
| An **agent token** | Can poll jobs and report status for that agent's environments. Cannot trigger a deployment. Revoke by disabling the agent. |
| A **test/staging agent host** | Test and staging VMs and the test/staging Vault policy — nothing of production. |
| The **production agent host** | Production VMs and production secrets. **The critical asset:** minimal software, only in the AET VPN, logs forwarded off-host, separate SSH key and Vault policy from test. |
| **Push access to an application repository** | Cannot change how it is deployed (playbooks are elsewhere). Can deploy commits they are allowed to deploy. |
| **Write access to the playbook repository** | Can change what is executed on the environments of its agents. Protect with branch protection and mandatory review; every run logs the revision used. |

Possible later hardening: jobs signed by Helios and verified by the agent; short-lived SSH certificates; artifact checksum pinning; time-limited enrollment tokens.

---

## 7. Configuration

### 7.1 Helios properties

| Property | Default | Meaning |
|---|---|---|
| `helios.deployment.require-tum` | `true` | Require `ROLE_TUM` to deploy to agent environments; `false` only during the pilot. |
| `helios.deployment.tum-idp-alias` | `tum` | Keycloak alias of the TUM identity provider. |
| `helios.agent.offline-after` | `PT1M` | No contact for longer → agent shown offline. |
| `helios.agent.silent-after` | `PT10M` | `IN_PROGRESS` job whose agent is silent this long → `FAILED`. |

### 7.2 Agent configuration (`config.yaml`)

```yaml
helios_url: https://helios.example.internal   # reachable from the AET VPN
token_file: /var/lib/helios-agent/token       # written at registration, mode 0600
poll_interval: 5s

repositories_dir: /var/lib/helios-agent/repositories  # clones live here, one per repository (the default)

vault:                                         # optional; if present, every job gets a token
  address: https://vault.aet.cit.tum.de
  role_id_file: /etc/helios-agent/vault-role-id        # mode 0600
  secret_id_file: /etc/helios-agent/vault-secret-id    # mode 0600

environments:                                  # the allow-list
  artemis-test1.artemis.cit.tum.de:            # Docker Compose based; must equal the Helios environment name
    repository: ls1intum/artemis-ansible       # the only repository allowed for this environment
    github_token_file: /etc/helios-agent/github-token   # optional, for private repositories; readable by the agent user (e.g. 0640 root:helios-agent)
    inventory: hosts                           # relative to the repository
    inventory_group: artemistest1              # passed to --limit
    timeout: 20m
  staging1.artemis.cit.tum.de:                 # VM based (WAR on several nodes)
    repository: ls1intum/artemis-ansible
    inventory: hosts
    inventory_group: artemis_staging1_nodes
    timeout: 30m
```

The two entries are the pilot targets and cover both target types: `artemis-test1.artemis.cit.tum.de` is Docker Compose based, `staging1.artemis.cit.tum.de` is VM based (three core and three agent nodes). Both use the same agent, the same contract (§7.3) and the same job; they differ only in the playbook, which is set in Helios (project default, overridable per environment, copied into the deployment at deploy time). Group names are those of the existing `artemis-ansible` repository; the environment names are those of the existing Helios environments.

First start: set `HELIOS_ENROLLMENT_TOKEN`; the agent registers, writes the token file and ignores the variable afterwards. The configuration is rejected at start-up if the inventory path is absolute or leaves the clone, if `repository` is not `owner/name`, if `inventory_group` is empty, if a timeout is not positive, or if the old keys `deployment_repository`, `ansible_inventory` or a per-environment `playbook` are present (the message names the replacement). A job is rejected if its playbook repository differs from the environment's `repository` or its branch or path is malformed.

### 7.3 Ansible contract

The agent runs exactly (working directory: the clone; `ansible.cfg` of the repository applies):

```
ansible-playbook <playbook path from the job> -i <inventory> --limit <inventory_group> \
  -e artifact_ref=<commit sha> -e environment=<helios environment name>
```

with `VAULT_ADDR` and `VAULT_TOKEN` in the environment. Playbooks shall: use `artifact_ref` to fetch the WAR (release asset or build artifact) or Compose configuration from the project's GitHub repository, failing **before touching the VM** if it does not exist; read secrets with `hashi_vault` and use `no_log: true` for tasks that handle them; be idempotent and update multi-node targets one node first; exit non-zero on any failure. Existing Artemis playbooks take `-e artemis_version=…`; a thin wrapper playbook maps `artifact_ref` to it.

---

## 8. The agent

A single static Go binary, `helios-agent -config <path>`, run as a systemd service (Linux amd64, arm64). Dependencies: Go standard library and one pinned YAML library; `git` and `ansible-playbook` on the host.

| Package | Responsibility |
|---|---|
| `cmd/helios-agent` | Start-up, registration on first run, signal handling. |
| `internal/config` | Load and validate the configuration, including that all paths stay inside the clone. |
| `internal/api` | HTTP client for the four calls of §5.1. |
| `internal/playbooks` | Update the clone (no shell) and return the revision. |
| `internal/vault` | AppRole login and `revoke-self`. Standard library only. |
| `internal/runner` | Build the command from an allow-listed environment, run it **without a shell**, stream output, enforce the timeout, kill the process group on timeout or cancel. |
| `internal/loop` | Poll, validate, prepare, run serially, batch logs (≤ 64 KiB every 2 s), heartbeat after 5 s without output, honour `cancelRequested`, buffer and re-send status and log. |

**Validation.** The environment name must be a key of the allow-list and the SHA must match `^[0-9a-f]{40}$`; otherwise the job is reported `FAILED` with a log line and nothing is executed. Nothing from the job is ever interpreted as command, path or option.

**Buffering.** If Helios is unreachable, status and log are kept in memory (10 MiB; oldest log lines dropped first, a terminal status never) and re-sent with exponential back-off.

---

## 9. Testing, rollout and operations

**Testing.** Server: JUnit 5 and Mockito for services and role mapping; integration tests on embedded PostgreSQL for the agent API, the exclusive claim under concurrency, the security filter chain, the sweeper exclusion and the timeout. Client: Angular unit specs. Agent: Go `testing` with `httptest` as fake Helios and fake Vault and a fake `ansible-playbook`; temporary Git repositories for the clone update. Named failure tests: two agents racing for one job; a report on a foreign job; repeated terminal status; the hourly recovery leaving agent deployments alone; a request without agent; oversized log; a job name with shell metacharacters; the Vault token never in command line or log; repository or Vault failure; revocation after cancel.

**Rollout.**

1. **Pilot on two existing environments, one per target type:** `artemis-test1.artemis.cit.tum.de` (Docker Compose) and `staging1.artemis.cit.tum.de` (VM). Create or reuse the playbook repository, build agent and queue, port the environment's playbook (check what its current GitHub workflow does around `ansible-playbook`: variables, migrations), set the method of both environments to *Helios Runner*. The TUM requirement may be off.
2. **TUM identity:** configure the TUM provider in Keycloak and switch the requirement on.
3. Move the remaining **test and staging** environments one at a time.
4. **Production agent and environments**, outside exam periods.
5. **Retire the old method** (long-term goal): delete deployment workflows and deploy secrets from GitHub, close the SSH gateway and, as a separate infrastructure change, remove Helios's public reachability (except the GitHub webhook endpoint). Removing the GitHub method from Helios is a follow-up.

Each environment switches independently, and a maintainer can switch back with one setting.

**Operations.** Install: binary, `config.yaml`, systemd unit; deploy the agent itself with Ansible. Monitoring: Helios shows an offline agent; collect journald in the central log system. Rotation: SSH keys and the Vault `secret_id` on a documented schedule; to rotate an agent token, disable the agent, release its environments (a disabled agent still owns them) and create a new one with them. Playbook repository: public, or one read-only token file per environment. Upgrade: replace the binary while idle; a job interrupted by a restart fails after the silence time.

---

## 10. Risks and open points

| # | Item | Handling |
|---|---|---|
| R-1 | `idp_link` must attach the TUM identity to the existing user and grant the role (§6.2). | First step of the TUM task; Admin-API fallback prepared. |
| R-2 | **Playbook effort:** some playbooks are missing; existing ones take `artemis_version`, not `artifact_ref`. | Per environment; a thin wrapper maps the variable. Does not block the platform. |
| R-3 | **Vault provisioning:** one AppRole and policy per tier must be created by a Vault policy admin, and `role_id`/`secret_id` must reach the agent host. | AppRole is enabled and documented for machines (the snapshot job uses it). Request the roles early; only `internal/vault` depends on the details. |
| R-4 | **Public reachability today:** until the reverse proxy stops exposing Helios, `/api/agent/**` is reachable from the internet. | Token-protected (256 bit, hashed); everything except `register` answers `401` without a valid token; `register` needs a single-use token. Fine for the pilot; remove the exposure before production environments move. |
| R-5 | **Public webhook endpoint:** `POST /github` must stay public for GitHub. | Not used for deployments; the webhook listener verifies GitHub's signature. NATS is only used inside the compose network, yet its host ports 4222 and 8222 are published in `compose.prod.yaml`; close them in the infrastructure change. |
| R-6 | **GitHub no longer sees** agent deployments (no GitHub deployment object or PR status); **serial execution** delays other environments of the same agent. | Accepted for the first release; Helios's history is the record; add another agent if needed. |
