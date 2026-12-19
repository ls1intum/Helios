# Helios Runner: playbooks from the project's repository, and setup guides

Status: design, for PR #1279 (`feature/helios-runner`). Date: 2026-12-16.

## Intent

Prof. Krusche's model for Helios Runner: runners are shared and operated centrally (ITG and the
Helios team set them up and give them access to each project's servers). Maintainers never operate a
runner; they write an Ansible playbook for their project, keep it in a GitHub repository (the
application repository or a separate one), and tell Helios where it is. The runner fetches that
repository for every job and runs the playbook.

Today the opposite holds: the playbook of each environment is fixed in the runner's local
`config.yaml`, and the runner works from one deployment repository (`artemis-ansible`). This change
moves the choice of branch and playbook into Helios and adds two in-app guides, so a maintainer can
onboard a project without help, and an operator can set up a runner VM from the guide.

Removing the GitHub deployment method is **not** part of this change; it follows in a later PR.

## Goals

1. Helios stores where the playbook is (GitHub repository, branch, playbook path) on two levels:
   - **Project default**, set on the playbook guide page ("Setup Helios Runner"). It applies to every
     environment of the repository.
   - **Environment override**, set on the environment edit page (below "Deployment Method"). When
     set, it replaces the project default for that environment; when empty, the environment uses
     the default.
   (Decided by the user on 2026-12-16.)
2. The runner fetches the repository named by the job, checks out the branch, and runs the playbook,
   but only if the repository is the one its `config.yaml` allows for that environment (decision A).
3. A "Setup Helios Runner" button left of "Sync Environments" opens a dialog: "Set up a runner VM"
   or "Set up an Ansible playbook". Each leads to a guide page.
4. VM guide page: the step-by-step commands used for `helios-runner-test.aet.cit.tum.de` (system
   user, Ansible venv, SSH key, binary, config, systemd unit, registration in Helios, assigning
   environments), updated for the new config format.
5. Playbook guide page: what Helios passes to a playbook, the repository layout expected, a complete
   example playbook and inventory, and a form to save the project default (repository/branch/path).
6. Deploying an environment set to Helios Runner without an effective playbook location is blocked with a clear
   message.

## Non-goals

- Removing the GitHub deployment method (later PR).
- Managing runners (create/enroll/assign) in a UI; the admin REST API stays as is. The VM guide shows
  the API calls.
- Fetching playbooks from anything other than GitHub over HTTPS.
- Secrets handling beyond what exists (files on the VM or optional Vault).

## Anti-goals

- A maintainer of project A must not be able to make a runner run code against project B's servers
  by editing Helios. (Decision A keeps the repository allow-list on the VM.)
- No credentials in Helios, in job payloads, in process arguments or in logs.

## Decision A: the VM pins the repository per environment

Chosen by the user on 2026-12-16. Helios supplies repository, branch and playbook path; the runner
runs the job only if the job's repository equals the repository its `config.yaml` lists for that
environment. Branch and path come from Helios.

Alternatives considered:

- **B.** The VM allows a GitHub organisation prefix (e.g. `ls1intum/`). Less setup per project, but
  any repository in the organisation can be used for any environment the runner serves.
- **C.** The VM trusts Helios fully. Simplest, but whoever can edit an environment can run code on a
  runner holding SSH keys for every project's servers.

> **TODO (open, remind the user when this work is done):** revisit A vs B/C with Prof. Krusche. A
> costs one config line per environment, which the operator writes anyway when giving the runner
> access to the project's servers.

## Runners per project

Decided by the user on 2026-12-16: many projects will be added, so a VM runs **one Helios Runner
per project**, each with its own Linux user (`helios-agent-<project>`), home and state directory
(`/var/lib/helios-agent-<project>`: token, clones, SSH keys, Ansible collections), configuration
(`/etc/helios-agent/<project>/config.yaml`, optional token files beside it) and systemd instance
(`helios-agent@<project>` of the template `agent/packaging/helios-agent@.service`). One runner
serves all environments of its project; the Ansible venv and the binary are shared.

Reason: separation between projects. A playbook of project A runs as A's user and cannot read the
SSH keys or tokens of project B, and a long deployment of one project does not block another
(a runner runs one job at a time). Decision A still applies within each runner, and the A/B/C
question above stays open. The VM guide is split into "once per VM" and "once per project"; adding
a project repeats only the second part. The single unit `helios-agent.service` stays for simple
setups.

## Design

### Helios (server)

- Migration `V63` adds three nullable columns `playbook_repository` (`owner/name`),
  `playbook_branch`, `playbook_path` to `repository_settings` (project default), to `environment`
  (override) and to `helios_deployment` (snapshot, below).
- The effective location of an environment is its override if set, else the project default, else
  none. The override is all-or-nothing: an environment never mixes fields of both levels.
- Validation on save (400 on violation):
  - repository: `^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`;
  - branch: `^[A-Za-z0-9._/-]+$`, no `..`, not starting with `-` or `/`;
  - path: relative, `^[A-Za-z0-9._/-]+\.ya?ml$`, no `..` segment, not starting with `/` or `-`.
  - All three set or all three empty. Branch defaults to `main` in the UI only.
- Editing either level: maintainer or above (the project default through the repository settings
  update, `@EnforceAtLeastMaintainer`; the override through the environment update, same rule as the
  deployment method).
- `GitRepoSettingsDto` exposes and accepts the default; `EnvironmentDto` exposes the override and
  the effective location (with whether it comes from the default), and the update path accepts the
  override.
- The **effective** location is **snapshotted onto the deployment** when it is created, like the `deployment_method` row marker: a change in Helios
  after the deploy click does not alter a queued job. `JobDto` gains `playbookRepository`,
  `playbookBranch`, `playbookPath`, read from that snapshot. (Builder's call, settled in review.)
- Changing the project default affects every environment without an override from the next
  deployment on; queued deployments keep their snapshot.
- Deploying (the manual deploy in `DeploymentService`, the only way an AGENT deployment is created)
  an AGENT environment without a playbook location fails with a
  clear 4xx message ("No Ansible playbook is configured for this environment"). Switching the method
  to AGENT is allowed without one (so the order of setup does not matter).

### Agent (Go)

New `config.yaml` (replaces `deployment_repository`, `ansible_inventory` and per-environment
`playbook`; strict parsing rejects the old keys, with an error message pointing to the new format):

```yaml
helios_url: https://helios-staging.aet.cit.tum.de
token_file: /var/lib/helios-agent-artemis/token   # per project: /var/lib/helios-agent-<project>/...
poll_interval: 5s
repositories_dir: /var/lib/helios-agent-artemis/repositories   # clones live here, one per repository
environments:
  artemis-test1.artemis.cit.tum.de:
    repository: ls1intum/artemis-ansible   # decision A: the only repository allowed here
    github_token_file: /etc/helios-agent/artemis/github-token  # optional; read access, only for private repositories
    inventory: hosts                        # relative to the repository
    inventory_group: artemistest1
    timeout: 20m
```

Per job:

1. Validate as today (allow-list keyed by the exact Helios environment name, SHA), plus: a job
   without a playbook location is rejected as FAILED with a log line saying it must be set in
   Helios; job repository equals the environment's `repository`
   (case-insensitive), branch and path pass the same patterns as on the server. Otherwise reject,
   nothing executed.
2. Clone `https://github.com/<owner>/<name>.git` into `<repositories_dir>/<owner>/<name>` if absent;
   then `git fetch --prune origin` and `git checkout --force --detach origin/<branch>` (as today).
   With the environment's `github_token_file` (per environment, so one token never needs access to
   every project's repository), the token is given to git through environment variables only
   (`GIT_CONFIG_COUNT`/`GIT_CONFIG_KEY_0`/`GIT_CONFIG_VALUE_0` setting
   `http.https://github.com/.extraHeader` to a Basic auth header, so it goes to github.com only),
   never in argv, URLs or logs.
3. Check the playbook path resolves inside the clone (no symlink escape) and exists.
4. Run `ansible-playbook <path> -i <inventory> --limit <group> -e artifact_ref=<sha> -e
   environment=<name>` in the clone, as today. Log the repository, branch and revision.

The PRE-DEPLOYMENT/RUNNING phase reporting from the previous change stays.

### Client

- Who sees what: the button, both guide pages and the forms are for maintainers and above (the same
  rule as "Sync Environments"); the VM guide contains no secrets.
- Environment list: "Setup Helios Runner" button (secondary, maintainers only) left of "Sync
  Environments". Opens a dialog with two choices; each navigates.
- Routes under `repo/:repositoryId/environment/`: `runner-setup/vm` and `runner-setup/playbook`.
- VM guide (`runner-setup/vm`): numbered steps with copyable command blocks, matching what was done
  on `helios-runner-test` (one-line commands, `env HOME=…` instead of `sudo -H`, the Ansible venv,
  SSH key and `~/.ssh/config`, binary install, config, systemd unit with the venv PATH, `POST
  /api/agents`, registration, `PUT /api/agents/{id}/environments`, checking the agent shows online).
  Placeholders (host, environment name) are shown as `<…>`.
- Playbook guide (`runner-setup/playbook`): what a playbook gets (`artifact_ref`, `environment`, the
  inventory group as `--limit`), repository layout, a complete example playbook and `hosts` file
  (based on `artemis-tests-deploy.yml`), what to ask the operator for (SSH access, the
  `config.yaml` entry), then the **project default** form (repository, branch, path, Save), and a
  read-only table of the repository's environments showing each one's effective location and
  whether it is the default or an override, with a link to the environment's edit page.
- Environment edit page: three override inputs below "Deployment Method" (same visibility). When
  empty, they show the project default as placeholder and a note "Uses the project default"; a
  "Use project default" action clears the override. Link to the playbook guide.
- Deploy button/dialog for an AGENT environment without a playbook location: disabled with a hint
  linking to the playbook guide.
- Texts in English, matching the existing wording ("Helios Runner", never "frontend"/"backend").

### Docs

- `agent/config.example.yaml`, `agent/README.md`, `docs/admin/agents.rst` and the design doc updated
  to the new config and flow.
- `~/Downloads/helios-runner-vm/config.yaml` regenerated for the VM (outside the repository, a
  manual handover step).

## Testing

- Server: integration tests for field validation and permissions, claim payload, deploy blocked
  without playbook.
- Agent: config parsing (new format, old keys rejected), repository mismatch rejected, path escape
  rejected, clone-then-fetch flow against a local bare repository, token never in argv.
- Client: specs for the dialog navigation, the form save, and the disabled deploy hint.

## Rollout on the test VM

Deploy the branch to staging, set the playbook location of test1 in Helios
(`ls1intum/artemis-ansible`, `feature/helios-runner-wrappers`,
`playbooks/helios-runner/artemis-tests-deploy.yml`), install the new binary and config on the VM,
restart, deploy test1.

## Left to the builder

Component structure, exact copy, layout of the guide pages, and how copy buttons are built (reuse
existing PrimeNG pieces).
