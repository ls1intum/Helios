# Helios Agent Deployment — Requirements

> **Note:** This is a historical design document. The *GitHub + Gateway* deployment method it compares against was retired in Helios 2.0.0; the Helios Runner is now the only deployment method.

| | |
|---|---|
| **Document** | Software Requirements Specification |
| **Feature** | Deployment through internal agents (*Helios Runner*) |
| **Version** | 1.2 — draft for review |
| **Date** | 2026-12-04 |
| **Owner** | Stephan Krusche (AET, Technical University of Munich) |
| **Companion** | [System Design](system-design.md) — explains *how* these requirements are met |

Requirements use **shall** (mandatory) and **should** (desirable). Identifiers (`FR-n`, `NFR-…`) are referenced by the System Design.

---

## 1. Introduction

### 1.1 Background and goal

Helios lets authorised people deploy software to test, staging and production VMs. Today a deployment dispatches a **GitHub Actions workflow** that runs on a self-hosted runner and reaches the VMs through an SSH gateway (the *GitHub + Gateway* method). It can be triggered from outside our network with a GitHub credential alone, and the runner has broad internal reach. The Helios VM is in the AET VPN but is currently also reachable from the internet through a reverse proxy.

**Goal:** a second deployment method, **Helios Runner**, in which

- people request deployments in Helios as today,
- small **agents** inside the AET VPN perform them on the VMs with Ansible over SSH,
- the agents give Ansible access to the secrets in **AET Vault**,
- the Ansible scripts live in a **deployment repository** separate from the application repositories, and
- only people with a **TUM identity** can deploy.

**Long-term**, all deployments run without GitHub. For the MVP both methods exist side by side, and a **maintainer decides per environment** which one is used. The feature shall be **as simple as possible**: reuse environments, locks, reviewers, history and the user interface, and add only what is missing.

### 1.2 Scope

**In scope:** per-environment choice of method; registration and administration of agents; job hand-over, execution, status, log and cancellation; Helios-native approvals for agent environments; the TUM identity requirement; Vault access for Ansible; test, staging and production environments.

**Out of scope:** replacing GitHub for builds and tests; Kubernetes; signed jobs, per-job containers and a Git-hosted allow-list (possible later hardening); artifact checksum pinning; rollback as a dedicated feature (a rollback is a deployment of an earlier commit); writing the content of the playbooks (per-environment migration work); removing Helios's public reachability (separate infrastructure change); removing the *GitHub + Gateway* method (long-term goal).

---

## 2. Overall description

### 2.1 Context

![Component diagram](diagrams/02-components.svg)

*Figure 1 — Logical architecture (details in the System Design).*

The Helios VM lives in the AET VPN. In the target state it is reachable only from the LRZ VPN (eduVPN), where users connect from, and from the AET VPN, where the agents run. Builds and tests stay on GitHub Actions; only the *deploy* step moves.

### 2.2 Actors and use cases

![Use case diagram](diagrams/01-use-cases.svg)

*Figure 2 — Use cases.*

| Actor | Role |
|---|---|
| **Developer** | Has write, maintain or admin permission on the repository and a linked TUM identity. Requests, cancels and watches deployments. |
| **Reviewer** | Named required reviewer of an environment; approves or declines. |
| **Maintainer** | Chooses the deployment method of an environment. |
| **Helios Admin** | Creates, enables, disables and assigns agents. |
| **helios-agent**, **Keycloak / TUM IdP**, **AET Vault** *(systems)* | Execute deployments; verify the TUM identity; hold the secrets. |

**UC-1 Request a deployment.** The developer picks environment and commit and presses *Deploy*. Helios checks repository role and TUM identity, locks the environment, checks that an enabled agent serves it and queues the deployment. An agent claims it, runs it and reports the result; Helios shows status and log. *Alternatives:* with required reviewers the deployment waits for approval (a decline cancels it); without a TUM identity the action is refused with an explanation and the user can link their TUM account; without an agent nothing is queued.

---

## 3. Functional requirements

### 3.1 Deployment method

| ID | Requirement |
|---|---|
| FR-1 | Each environment has a *deployment method*: `GITHUB` (shown as *GitHub + Gateway*, the existing method, default) or `AGENT` (shown as *Helios Runner*). A maintainer can change it per environment in the user interface; it applies to the next deployment and can be reverted at any time. |
| FR-2 | For an `AGENT` environment a deployment request is queued for an agent instead of dispatching a GitHub workflow; for `GITHUB` environments nothing changes. Existing environment rules (enabled, locking, deployment in progress) apply. The request is refused with a clear message, leaving no record, if the commit SHA is not 40 hexadecimal characters or no enabled agent serves the environment. |

### 3.2 Authorization and approval

| ID | Requirement |
|---|---|
| FR-3 | Deploying to an `AGENT` environment requires a **linked TUM identity and** the repository role required today (test/staging: write, maintain or admin; production: admin), enforced by the Helios server. Machine accounts cannot deploy. A user without TUM identity sees why and can start linking in the user interface. The TUM requirement is switchable by configuration (default on; off only for the pilot). |
| FR-4 | If an `AGENT` environment has required reviewers, a deployment waits for approval **in Helios** and cannot be claimed before. Reviewers are explicitly named users with a TUM identity; self-review is refused where the environment prevents it; environments whose reviewers are only teams are rejected. A decline cancels the deployment. |

### 3.3 Agents

| ID | Requirement |
|---|---|
| FR-5 | A Helios admin creates an agent, assigns environments (an environment has at most one agent) and receives a one-time enrollment token. The agent registers once and receives its own token; tokens are stored only as hashes. An admin can disable an agent, which is then refused immediately. Helios shows whether the agent of an environment is online. |

### 3.4 Execution

| ID | Requirement |
|---|---|
| FR-6 | Agents **pull** work over outbound HTTPS and listen on no port. Each queued deployment goes to **exactly one** agent serving its environment, also under concurrent requests. An agent runs one job at a time. |
| FR-7 | A job carries parameters only: job id, environment name, commit SHA, requester. The agent runs only the playbook that its **local configuration** assigns to the environment, and reports a job with an unknown environment or an invalid SHA as failed without running anything. |
| FR-8 | The agent runs `ansible-playbook` against the VMs over SSH, with a per-environment timeout. Playbooks support WAR on systemd and Docker Compose; WAR files and Compose configuration come from the application's GitHub repository at the requested commit. |
| FR-9 | Playbooks and inventory live in a **deployment repository that is separate from the application repositories**. Before each job the agent brings its local clone up to date and logs the revision. A job never selects repository, revision or path. If the update fails, the job fails. |
| FR-10 | The agent gives Ansible access to **AET Vault** for one job through a **short-lived Vault token**, obtained with a machine identity of the agent that is limited to the secrets of its tier (test/staging or production). Ansible reads the secrets itself. The token is passed through the process environment — never on the command line, in the job, in Helios or in the log — and revoked after the job. If no token can be obtained, the job fails before anything runs. |

### 3.5 Status, log, cancellation and failure

| ID | Requirement |
|---|---|
| FR-11 | The agent streams the run's output and reports a terminal status for every job; repeating a report has no further effect. Helios stores the log per deployment (64 KiB per request, 5 MiB per deployment, visible truncation marker), shows it to users with write permission, and records requester, approver, commit, environment, agent, timestamps and outcome in the history. If Helios is unreachable, the agent buffers status and log; a terminal status is never dropped. |
| FR-12 | A user who may deploy can cancel. A waiting or queued deployment is cancelled immediately; a running one is stopped by the agent after it learns about the request. |
| FR-13 | If the agent of a running deployment is silent longer than a configured time, Helios marks the deployment failed so that the environment is not blocked. A long job without output is not mistaken for a silent one. Helios's existing recovery of orphaned deployments does not touch agent deployments. |
| FR-14 | An operator guide describes agent set-up and configuration, the deployment repository, Vault access, the TUM identity provider, key handling, and the pilot and migration procedure. |

---

## 4. Non-functional requirements

| ID | Requirement |
|---|---|
| NFR-S-1 | **Network.** In the target state Helios is reachable only from the LRZ VPN (users) and the AET VPN (agents). The one exception is the GitHub webhook endpoint (`POST /github`), which GitHub calls from the internet; it plays no part in deployments. Agents have no inbound port. The agent API is token-protected regardless of network position. Removing today's public reachability is a separate infrastructure change. The application contains no IP allow-lists; the VPNs are the boundary. |
| NFR-S-2 | **Helios holds no deploy credentials and no secrets.** SSH keys exist only on the agent host; secrets only in AET Vault. The agent handles nothing but a short-lived Vault token. |
| NFR-S-3 | A compromised Helios can at worst start an allow-listed playbook with a commit SHA on an environment the agent serves. It cannot run other code and cannot obtain secrets. |
| NFR-S-4 | Production and test/staging use **separate agents** with separate SSH keys and separate Vault identities and policies. |
| NFR-S-5 | Agent tokens are high-entropy random values, stored hashed and compared in constant time. |
| NFR-S-6 | A stolen GitHub credential alone does not allow deployment. |
| NFR-R-1 | If an agent is down, queued deployments stay queued and the user interface shows the agent as offline; nothing is lost or executed twice. If Helios is down, no new deployment starts; a running one finishes and its result is delivered afterwards. |
| NFR-P-1 | A queued deployment is picked up within one polling interval (default 5 s). Polling load is negligible for ten agents. |
| NFR-M-1 | The agent is a **single static Go binary** with minimal dependencies, small enough for two or three maintainers to review completely. |
| NFR-M-2 | Existing Helios concepts are reused, not duplicated: environments, locks, reviewers and approvals, history, status views. |
| NFR-M-3 | Environments migrate **one at a time**. The *GitHub + Gateway* method stays available until the last environment has moved; retiring it is a follow-up. |
| NFR-M-4 | Project-specific deployment knowledge lives in the playbooks of the deployment repository — not in Helios, the application repositories or the agent. Adding a project does not change the agent. |
| NFR-O-1 | The agent runs as a systemd service on Linux (amd64, arm64) and logs to standard output. The deploy user interface stays as today, extended only by explanations (TUM link, agent offline), the method setting and the log view. |

---

## 5. Assumptions and constraints

| # | Statement |
|---|---|
| A-1 | Agents can reach Helios (VM in the AET VPN), AET Vault, the deployment repository, and the target VMs via SSH. |
| A-2 | Keycloak, as used by Helios, can be configured with TUM as an **OpenID Connect** identity provider. TUM identities are managed outside this feature. |
| A-3 | Some playbooks exist already — the Artemis Ansible repository, for instance, reads secrets from AET Vault with Ansible's `hashi_vault` lookup — others have to be written. Porting is part of migrating an environment, not a precondition of the platform. |
| A-4 | AET Vault offers a non-interactive machine login and a KV version 2 engine. Checked: AppRole is enabled and documented for machines, KV v2 is used by the Artemis playbooks. A Vault policy admin has to create one AppRole and policy per tier. |
| A-5 | Only the GitHub webhook endpoint (`POST /github`, behind the reverse proxy) has to stay public; NATS itself is used only inside the Helios compose network. The feature works with Helios publicly reachable (today) and not (target). |
| A-6 | Builds and tests stay on GitHub Actions. The status push of deployed applications keeps its shared-secret protection. |
| C-1 | The agent is written in Go; the server remains Java/Spring Boot and the client Angular. Targets are VMs (systemd or Docker Compose). |

---

## 6. Acceptance criteria

The feature is accepted for the **pilot** when, on two existing environments of different target types — `artemis-test1.artemis.cit.tum.de` (Docker Compose) and `staging1.artemis.cit.tum.de` (VM-based) — criteria 1 and 5–10 hold for both, and criteria 2–4 hold on at least one:

1. A developer with a linked TUM identity deploys from Helios and sees *queued → in progress → success* with a live log.
2. A user without TUM identity is refused with an explanation and a working *Link TUM account* action.
3. With two agents polling, a queued job is executed by exactly one.
4. With required reviewers, nothing starts before approval; a decline cancels.
5. Cancelling a running deployment stops the playbook and ends in `CANCELLED`.
6. Stopping the agent mid-run ends in `FAILED` within the configured silence time and releases the environment.
7. A job with an unknown environment or malformed SHA is rejected without running anything; a disabled agent is refused.
8. A secret in Vault reaches the playbook; the Vault token appears neither in the job, in Helios nor in the log.
9. A change committed to the deployment repository is used by the next job, and the log names the revision.
10. A maintainer switches the environment between *Helios Runner* and *GitHub + Gateway* and back; the next deployment uses the selected method. All `GITHUB` environments deploy exactly as before.

**Production use** additionally requires the TUM requirement switched on, a separate production agent with its own Vault identity, and the operator guide followed once by someone who did not write it.

---

## 7. Glossary

| Term | Meaning |
|---|---|
| **Agent** | The `helios-agent` program on an agent host in the AET VPN; polls Helios and runs deployments. |
| **AET Vault** | The AET secret store (HashiCorp Vault). |
| **Application repository** | GitHub repository of the software being deployed; contains no deployment scripts. |
| **Deployment method** | Per-environment setting chosen by a maintainer: `GITHUB` (*GitHub + Gateway*, existing) or `AGENT` (*Helios Runner*, new). |
| **Deployment repository** | Git repository with the Ansible playbooks and inventory; separate from every application repository. |
| **GitHub + Gateway** | The existing method: a GitHub Actions workflow reaches the VMs through an SSH gateway. |
| **Helios Runner** | The new method: the agent deploys on request from Helios. |
| **Enrollment token** | One-time secret with which a new agent registers and obtains its own token. |
| **Job** | One deployment handed to an agent: job id, environment name, commit SHA, requester. |
| **Playbook** | An Ansible file describing the deployment steps of an environment. |
| **TUM identity** | A login through the TUM identity provider (OpenID Connect via Keycloak). |
| **LRZ VPN / eduVPN** | VPN of the Leibniz Supercomputing Centre; in the target state the only way for users to reach Helios. |
| **AET VPN** | The stricter VPN in which the Helios VM, agents, Vault and target VMs live. |
