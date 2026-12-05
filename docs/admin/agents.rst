=====================================
Deployment Agents (Helios Runner)
=====================================

.. contents:: Content of this document
    :local:
    :depth: 2

This guide is for administrators who set up deployment agents and run the pilot.
It explains how the **Helios Runner** deployment method works, what you have to prepare
(deployment repository, AET Vault, Keycloak), how to create and install an agent, and how to roll
the method out environment by environment.

For the design background see the System Design and Requirements documents in
``docs/design/agent-deployment/``.

Overview
--------

Every environment in Helios has a **deployment method**, chosen by a maintainer in the
environment's edit form:

.. list-table::
   :header-rows: 1

   * - Method
     - What happens when someone deploys
   * - **GitHub + Gateway** (default)
     - Helios dispatches a GitHub Actions workflow, which reaches the target VMs through an SSH
       gateway. Nothing changes for these environments.
   * - **Helios Runner**
     - The deployment becomes a job in a queue inside Helios. An **agent** inside the AET VPN picks
       it up, updates its clone of the **deployment repository**, obtains a short-lived Vault token,
       runs the environment's Ansible playbook over SSH and reports status and log back to Helios.

Both methods exist side by side. Each environment switches on its own and can be switched back with
one setting. The long-term goal is to retire *GitHub + Gateway*.

How a deployment with Helios Runner works:

#. A user with a linked TUM identity clicks *Deploy*. Helios checks the repository role and the TUM
   identity, locks the environment and checks that an enabled agent serves it (otherwise the request
   is refused with ``409`` before anything is stored).
#. The deployment is ``WAITING`` (reviewers required) or ``QUEUED``. Approvals happen in Helios.
#. The agent polls Helios every 5 seconds, claims the oldest queued job of its environments (exactly
   one agent gets a job), and validates it against its local ``config.yaml``.
#. The agent updates the deployment repository, logs in to Vault, runs the playbook with the
   deployment repository as working directory, streams the output to Helios and reports
   ``DEPLOYMENT_SUCCESS``, ``FAILED`` or ``CANCELLED``. The Vault token is revoked after every run.

A job only carries parameters (environment name and commit SHA). The agent's local configuration is
the **allow-list** of what can run, so a compromised Helios can only start playbooks that the owner of
the agent approved.

Network
-------

.. list-table::
   :header-rows: 1

   * - Zone
     - Contents
   * - **AET VPN**
     - The Helios VM (reverse proxy, client, application server, Keycloak, PostgreSQL), the agent
       hosts, AET Vault and the target VMs. Agents call Helios, Vault and the VMs inside this VPN.
   * - **LRZ VPN (eduVPN)**
     - Where users connect from. In the target state this is their only way to Helios.
   * - **Internet**
     - No inbound access, with one exception: the **GitHub webhook endpoint** (``POST /github``),
       which GitHub calls and which verifies GitHub's signature. Outbound only: Helios to GitHub,
       Keycloak to the TUM identity provider, agent hosts to GitHub (deployment repository,
       artifacts).

Agents open **no port**: they only make outbound HTTPS calls to Helios (pull model).

.. note::

   Today the Helios VM is additionally reachable from the internet through the reverse proxy.
   Removing this is a separate infrastructure change. The feature works in both states, because the
   agent API (``/api/agent/**``) is protected by agent tokens and agents reach Helios inside the AET
   VPN either way. Until the public reachability is removed, ``/api/agent/**`` can be reached from
   the internet: every call except ``register`` answers ``401`` without a valid token and ``register``
   needs a single-use enrollment token. This is acceptable for the pilot; remove the exposure before
   production environments move to agents.

The application contains **no IP allow-lists**; the VPNs are the boundary.

Prerequisites
-------------

Before you create the first agent, make sure you have:

- a **deployment repository** (see below),
- an **AppRole** in AET Vault for each agent, created by a Vault policy administrator
  (request these early),
- a Linux host in the AET VPN for the agent, with ``git`` and ``ansible-playbook`` installed, the SSH
  key for the target VMs, and network access to Helios, Vault, the target VMs and GitHub,
- repository admin permission in Helios,
- for production use: the TUM identity provider in Keycloak (see :ref:`agents-tum`).

Deployment repository
~~~~~~~~~~~~~~~~~~~~~

The Ansible playbooks and the inventory live in a **deployment repository** that is separate from
every application repository (for Artemis this is the existing ``artemis-ansible`` repository).
This way, developers who can push to an application cannot change how it is deployed.

- The agent host keeps a local clone (``deployment_repository.dir``). Before **every** job the agent
  runs ``git fetch --prune origin`` and ``git checkout --force --detach origin/<branch>`` in the
  clone and writes the revision to the job log (``deployment repository at <revision>``). Local
  changes in the clone are discarded. If this fails (or takes longer than five minutes), the job
  ends as ``FAILED`` and nothing is executed.
- Clone it with a **read-only deploy key**, one key per agent host. The agent only needs read access
  and never handles the credential: ``git`` runs as the agent's user with terminal prompts disabled,
  so the key must work without interaction (no passphrase prompt, GitHub's host key already in
  ``known_hosts``).
- Protect the configured branch with **branch protection and mandatory review**. Whoever can write
  to this branch can change what is executed on the environments of the agent.
- ``git`` must be installed on the agent host. The clone must exist before the first start.
- The repository's ``ansible.cfg`` applies, because Ansible runs with the clone as working directory.

Creating an agent and enrolling it
----------------------------------

Agents are managed by repository admins and only within the caller's repository.

#. **Create the agent.** Use the API as a repository admin (the endpoint requires the same
   authentication as the rest of the Helios API, for example the ``Authorization`` header of a
   logged-in admin and the ``X-Repository-Id`` header):

   .. code-block:: bash

      curl -X POST https://<helios-host>/api/agents \
        -H "Authorization: Bearer <admin access token>" \
        -H "X-Repository-Id: <repository id>" \
        -H "Content-Type: application/json" \
        -d '{"name": "artemis-test-agent", "environmentIds": [12, 13]}'

   The answer ``201`` contains ``id``, ``name`` and the one-time ``enrollmentToken``
   (``enr-…``). **It is shown only here.** ``400`` means an environment belongs to another repository;
   ``409`` means an environment is already served by another agent (at most one agent per
   environment). An agent created without environments can be claimed by any repository admin
   and receives environments later with ``PUT /api/agents/{id}/environments``.

#. **Hand the enrollment token to the person installing the agent.** The token is single use.

#. **Start the agent with** ``HELIOS_ENROLLMENT_TOKEN`` **set** (see
   :ref:`agents-systemd`). On the first start the agent registers, receives its own token
   (``agt-…``) and stores it in ``token_file`` with mode ``0600``. Afterwards it ignores the
   variable.

Other administration calls:

.. list-table::
   :header-rows: 1

   * - Call
     - Purpose
   * - ``GET /api/agents``
     - List agents with ``enabled``, ``lastSeenAt``, ``online`` and ``environmentIds``.
   * - ``PUT /api/agents/{id}/enabled`` with ``{"enabled": false}``
     - Disable or enable an agent. Disabling **permanently invalidates its token**; the agent gets
       ``401`` on its next call. Disabling also **aborts a running deployment**: the agent stops the
       playbook when Helios rejects its log, and the job ends as ``FAILED`` after
       ``helios.agent.silent-after``.
   * - ``PUT /api/agents/{id}/environments`` with ``{"environmentIds": [...]}``
     - Change the environments the agent serves (errors as for create).

.. important::

   To **rotate an agent token**, disable the agent and create a new one. Re-enabling a disabled
   agent does not make its old token valid again.

Choosing the deployment method of an environment
------------------------------------------------

A maintainer opens the environment's edit form and selects **Helios Runner** instead of
**GitHub + Gateway**. The setting can be changed back at any time; the next deployment uses the
method that is selected at that moment.

For an agent environment, note:

- A deployment needs an **enabled agent** that serves the environment; otherwise Helios refuses it.
- A deployment in ``WAITING``, ``QUEUED`` or ``IN_PROGRESS`` blocks further deployments to that
  environment until it finishes or is cancelled. While it does, the environment's deployment method
  cannot be changed either (``409``). Every deployment keeps the method it was created with, so an
  agent only ever claims deployments created for *Helios Runner*, and GitHub events never touch them.
- If the agent is offline (no contact for ``helios.agent.offline-after``, default one minute), the
  environment shows an **Agent offline** tag and queued jobs wait until the agent is back.
- Agent deployments are timed out **only** by the silence timeout: if an agent is silent for
  ``helios.agent.silent-after`` (default ten minutes) while a job is ``IN_PROGRESS``, Helios sets it
  to ``FAILED`` and the environment is free again. Waiting or queued jobs are never failed by a timeout.
- An agent runs one job at a time and does not poll while it runs one. If an agent crashes or is
  restarted during a job (systemd restarts it after ten seconds, so it is never silent long enough for
  the silence timeout), its first poll after the restart sets that job to ``FAILED`` with the log
  line ``agent restarted; job abandoned`` before it claims a new one.
- If a job was already ended in Helios while the agent was cut off (for example by the silence
  timeout), the agent's next log or status call tells it to stop the playbook.
- **Approvals** happen in Helios. Required reviewers must be **explicit users** (a team as
  reviewer is rejected) and need a linked TUM identity.
- Users with write permission see the **live log**. Cancelling a waiting or queued deployment is
  immediate; cancelling a running one makes the agent stop the playbook's process group and report
  ``CANCELLED``.

Helios properties
~~~~~~~~~~~~~~~~~

.. list-table::
   :header-rows: 1

   * - Property
     - Default
     - Meaning
   * - ``helios.deployment.require-tum``
     - ``true``
     - Require a linked TUM identity to deploy to agent environments.
   * - ``helios.deployment.tum-idp-alias``
     - ``tum``
     - Alias of the TUM identity provider in Keycloak.
   * - ``helios.agent.offline-after``
     - ``PT1M``
     - No contact for longer: the agent is shown as offline.
   * - ``helios.agent.silent-after``
     - ``PT10M``
     - ``IN_PROGRESS`` job whose agent is silent this long: ``FAILED``.

.. _agents-config:

Agent configuration (``config.yaml``)
-------------------------------------

An annotated example is shipped as ``agent/config.example.yaml``:

.. code-block:: yaml

   helios_url: https://helios.example.internal   # reachable from the AET VPN
   token_file: /var/lib/helios-agent/token       # written at registration, mode 0600
   poll_interval: 5s

   deployment_repository:                         # local clone, set up by the operator
     dir: /opt/artemis-ansible                    # separate from the application repositories
     branch: main                                 # brought up to date before every job
   ansible_inventory: hosts                       # relative to deployment_repository.dir

   vault:                                         # optional; if present, every job gets a token
     address: https://vault.aet.cit.tum.de
     role_id_file: /etc/helios-agent/vault-role-id        # mode 0600
     secret_id_file: /etc/helios-agent/vault-secret-id    # mode 0600

   environments:                                  # the allow-list
     artemis-test1.artemis.cit.tum.de:            # must equal the Helios environment name
       inventory_group: artemistest1              # passed to --limit
       playbook: playbooks/artemis-tests/artemis-tests.yml   # relative to the clone
       timeout: 20m
     staging1.artemis.cit.tum.de:
       inventory_group: artemis_staging1_nodes
       playbook: playbooks/artemis-staging1/nodes-version-update.yml
       timeout: 30m

.. list-table::
   :header-rows: 1

   * - Key
     - Meaning
   * - ``helios_url``
     - Base URL of Helios as reachable from the agent host. Must be ``https``; ``http`` is accepted
       only for ``localhost``, ``127.0.0.1`` and ``::1``.
   * - ``token_file``
     - Where the agent token is stored after registration (mode ``0600``).
   * - ``poll_interval``
     - How often an idle agent asks for a job.
   * - ``deployment_repository.dir`` / ``.branch``
     - The local clone and the branch that is checked out before every job (default ``main``;
       letters, digits and ``. _ / -`` only).
   * - ``ansible_inventory``
     - Inventory path, relative to the clone.
   * - ``vault``
     - Optional. ``address`` (``https`` URL; ``http`` only for a loopback host) and
       ``role_id_file`` / ``secret_id_file``, the files
       holding the AppRole ``role_id`` and ``secret_id``. If the section is present, all three keys
       are required. Without it, jobs run without a Vault token.
   * - ``environments``
     - The allow-list, see below.

**Allow-list semantics.** A job is run only if its environment name is a key under ``environments``
and its commit SHA matches ``^[0-9a-f]{40}$``. Otherwise the agent reports the job as ``FAILED`` with
a log line and executes nothing. The key must equal the Helios environment name exactly. Nothing from
a job is ever interpreted as a command, path or option, and no shell is used.

**Validation at start-up.** The agent refuses to start if the file contains an unknown or misspelled
key, if a playbook or inventory path is absolute or leaves the clone, if ``inventory_group`` is empty,
if a ``timeout`` is not positive, if the branch name contains other characters than the ones above, or
if a ``vault`` section is incomplete. A job that
exceeds its timeout is killed (the whole process group) and ends as ``FAILED``.

Ansible contract
~~~~~~~~~~~~~~~~

The agent runs exactly the following, with the clone as working directory:

.. code-block:: text

   ansible-playbook <playbook> -i <ansible_inventory> --limit <inventory_group> \
     -e artifact_ref=<commit sha> -e environment=<helios environment name>

The agent passes **only** ``VAULT_ADDR`` and ``VAULT_TOKEN`` in the process environment for secrets;
there is no secrets file and nothing is passed on the command line. Without a ``vault`` section
neither variable is added.

Ansible prints a warning that ``environment`` is a reserved name when it is passed with ``-e``. The
warning is harmless: playbooks should read the value as the variable ``environment`` (for example
``{{ environment }}`` or ``vars['environment']``) and must not rely on the play keyword of the same
name.

Playbooks must:

- use ``artifact_ref`` to fetch the WAR (release asset or build artifact) or the Compose
  configuration from the project's GitHub repository at that commit, and **fail before touching the
  target** if it does not exist,
- read secrets with the ``hashi_vault`` lookup and use ``no_log: true`` for tasks that handle them,
- be idempotent, update multi-node targets one node first, and exit non-zero on any failure.

The existing Artemis playbooks take ``-e artemis_version=...``. Add a thin **wrapper playbook** that
maps ``artifact_ref`` to ``artemis_version`` and imports the existing playbook; point ``playbook:`` in
``config.yaml`` at the wrapper.

AET Vault
---------

Playbooks read their secrets themselves with Ansible's ``hashi_vault`` lookup (KV version 2, mount
``artemis``; token authentication is configured in the deployment repository's ``ansible.cfg``).
The agent never reads a secret value; it only supplies a short-lived token.

Because an agent needs a non-interactive identity, every agent gets an **AppRole**:

- Create **one AppRole and one policy per tier.** The policy allows reading only that tier, for
  example ``artemis/data/test/*`` for the test and staging agent and ``artemis/data/production/*`` for
  the production agent.
- Put the ``role_id`` and ``secret_id`` into the files named in ``vault.role_id_file`` and
  ``vault.secret_id_file`` on the agent host, mode ``0600``, owned by the agent's user.
- Per job, the agent reads both files, logs in with the AppRole
  (``POST /v1/auth/approle/login``), passes ``VAULT_ADDR`` and ``VAULT_TOKEN`` to
  ``ansible-playbook`` and revokes the token with ``POST /v1/auth/token/revoke-self`` when the run
  ends (also after timeout, cancel or agent shutdown). A rotated ``secret_id`` takes effect with the
  next job; no restart is needed. If revoking fails, the log says so and the token expires with its
  TTL. The token, ``role_id`` and ``secret_id`` never appear in an agent log message. Should a playbook
  print the token, the agent replaces it with ``[redacted]`` before the line enters the job log.
- The agent follows a redirect from Vault only within the configured scheme and host, so the
  ``secret_id`` and tokens are never sent to another server.
- The AppRole's token TTL must be **longer than the longest job timeout**.
- **Rotate the** ``secret_id`` on a documented schedule and update the file on the agent host.
- Which secrets are read is decided by the playbooks in the deployment repository, never by a job.

If the Vault login fails, the job ends as ``FAILED`` with the reason in the log and nothing is
executed.

Keys and tiers
--------------

- The **SSH key** for the target VMs lives **only on the agent host**, readable only by the agent's
  user. Helios never sees it.
- Run **one agent per tier**: a separate agent for test/staging and another for production, each
  with its own SSH key and its own Vault AppRole and policy. A compromised test agent then cannot
  reach production.
- The production agent host is the most critical asset: install minimal software, keep it only in the
  AET VPN, forward its logs off the host, and use a separate SSH key and Vault policy.
- Use one read-only deploy key per agent host for the deployment repository.

.. _agents-systemd:

Installing the agent with systemd
---------------------------------

The agent is a single static Go binary, started as ``helios-agent -config <path>``.
It needs ``git`` and ``ansible-playbook`` on the host.

#. Install the binary (for example to ``/usr/local/bin/helios-agent``), create a dedicated user and
   the directories for the token and configuration.
#. Copy ``agent/config.example.yaml`` to ``/etc/helios-agent/config.yaml`` and adapt it (see
   :ref:`agents-config`). Create the clone of the deployment repository.
#. Install the unit ``agent/packaging/helios-agent.service`` to ``/etc/systemd/system/``.
#. For the **first start only**, provide the enrollment token to the service, for example with a
   drop-in file (``systemctl edit helios-agent``)::

      [Service]
      Environment=HELIOS_ENROLLMENT_TOKEN=enr-<token from the create call>

#. Run ``systemctl enable --now helios-agent``, check ``journalctl -u helios-agent`` for the
   registration, then **remove the drop-in** and restart. The token file now holds the agent's
   own token.
#. Verify in Helios (``GET /api/agents``) that the agent is ``online``.

Operations:

- Collect the journald log of the agent in the central log system.
- Upgrade by replacing the binary while the agent is idle. A job interrupted by a restart is set to
  ``FAILED`` when the restarted agent polls again (log line ``agent restarted; job abandoned``).
- If Helios is unreachable, the agent keeps status and log in memory and re-sends them with back-off;
  a running job finishes meanwhile. If Helios is reachable but keeps failing to store the remaining
  log of a finished job (five server errors in a row), the agent discards that log and reports the
  status anyway.
- Control characters in the playbook output (except tab) are removed before the output is sent.
- Deploy the agent itself with Ansible.

.. _agents-tum:

TUM identity (Keycloak)
-----------------------

Deploying to, approving for and cancelling on agent environments requires a **linked TUM identity**
(the realm role ``tum``) in addition to the GitHub repository role. Users keep logging in with
GitHub; they link their TUM account once with the *Link TUM account* button next to *Deploy*.

.. important::

   This raises the bar only for GitHub accounts that have **never** been linked. The ``tum`` role is
   stored on the Keycloak user, so every later login of a linked user -- including one with GitHub
   credentials alone -- carries ``ROLE_TUM``. A stolen GitHub credential of a linked user can
   therefore still deploy to agent environments. Requiring a step-up, i.e. a session that was
   authenticated through the ``tum`` identity provider, is an **open design decision that must be
   settled before production**.

The Keycloak setup (OpenID Connect identity provider with alias ``tum``, link only, and a *Hardcoded
Role* mapper that grants the realm role ``tum``) is described in
:ref:`keycloak-tum-identity`. Use the values of the TUM identity provider that you receive from the
responsible team; do not commit them anywhere.

.. warning::

   **Unlinking a TUM account does not remove the** ``tum`` **role.** Keycloak mappers only add it.
   To revoke someone's right to deploy to agent environments, an admin must remove the ``tum`` realm
   role manually under *Users* -> user -> *Role mapping* in Keycloak.

``helios.deployment.require-tum``:

- ``true`` (default): deploying, approving and cancelling for agent environments needs the ``tum``
  role.
- ``false``: only the repository role is needed. Use this **only for the test pilot**, before the TUM
  provider is configured; switch it on again before moving more environments, and it must be on for
  production.

Pilot checklist
---------------

The pilot covers two existing environments of different target types:

.. list-table::
   :header-rows: 1

   * - Environment
     - Type
     - Playbook (deployment repository)
     - Inventory group
   * - ``artemis-test1.artemis.cit.tum.de``
     - Docker Compose
     - ``playbooks/artemis-tests/artemis-tests.yml``
     - ``artemistest1``
   * - ``staging1.artemis.cit.tum.de``
     - VM (WAR on several nodes)
     - ``playbooks/artemis-staging1/nodes-version-update.yml``
     - ``artemis_staging1_nodes``

**Platform setup (once)**

#. Create or reuse the deployment repository, set up branch protection and a read-only deploy key.
#. Request the Vault AppRole and policy for the test/staging tier early.
#. Set up the agent host, write ``config.yaml`` with both environments, install the agent,
   create the agent in Helios with both environments, enroll it and check that it is online.
#. ``helios.deployment.require-tum`` may be ``false`` for the pilot.

**For each environment**

#. The playbook exists in the deployment repository. Add the ``artifact_ref`` wrapper (existing
   playbooks take ``artemis_version``).
#. Check what the environment's current GitHub workflow does around ``ansible-playbook`` -- secrets,
   variables, database migrations -- and reproduce it in the playbook.
#. Its secrets are in Vault under the tier's path and the AppRole policy can read them.
#. In Helios, set the deployment method of the environment to **Helios Runner**.
#. Verify:

   - **Deploy:** a deployment goes *queued*, *in progress*, *success* with a live log, and the log
     names the deployment repository revision.
   - **Cancel:** cancelling a running deployment stops the playbook and ends in ``CANCELLED``.
   - **Approval:** with required reviewers (explicit users), nothing starts before approval, and a
     decline cancels.
   - **Offline tag:** stop the agent and check that the environment shows *Agent offline*; stop it
     during a run and check that the deployment ends as ``FAILED`` within ``helios.agent.silent-after``
     and the environment is released.
   - **Rejection:** a job for an unknown environment or with a malformed SHA runs nothing; a disabled
     agent is refused.
   - **Secrets:** a Vault secret reaches the playbook, and the Vault token appears neither in the job,
     in Helios nor in the log.
   - **Changed playbook:** commit a change to the deployment repository and check that the next job
     uses it.
   - **Switch back:** set the environment back to *GitHub + Gateway*, deploy, and then switch to
     *Helios Runner* again. Other environments with *GitHub + Gateway* must deploy exactly as before.

**Once, on at least one environment**

- With the TUM requirement on: a user without a TUM identity is refused with an explanation and a
  working *Link TUM account* action.
- With two agents polling, a queued job is executed by exactly one.

Rollout order
~~~~~~~~~~~~~

#. **Pilot** on the two environments above; the TUM requirement may be off.
#. **TUM identity:** configure the TUM provider in Keycloak and switch the requirement on.
#. Move the remaining **test and staging** environments one at a time.
#. **Production agent and environments**, outside exam periods. This needs the TUM requirement on, a
   separate production agent with its own Vault identity, the public reachability of Helios removed,
   and this guide followed once by someone who did not write it.
#. **Retire the old method** (long-term goal): delete the deployment workflows and deploy secrets
   from GitHub, close the SSH gateway and, as a separate infrastructure change, remove Helios's public
   reachability (except the GitHub webhook endpoint).

Troubleshooting
---------------

.. list-table::
   :header-rows: 1

   * - Situation
     - Behaviour and action
   * - Agent is down
     - Jobs stay ``QUEUED``; the environment shows *Agent offline*. Restart the agent.
   * - Agent died during a job
     - When the agent is back (systemd restarts it), its first poll sets the job to ``FAILED`` with
       the log line ``agent restarted; job abandoned``. If it stays down, the job is ``FAILED`` after
       ``helios.agent.silent-after``. Either way the environment is free again.
   * - Deployment is refused with ``409``
     - No enabled agent serves the environment, or the required reviewers are not explicit users or
       leave nobody eligible to approve. Check ``GET /api/agents`` and the reviewer rule.
   * - Deployment fails with *Deployment is still in progress, please wait.* (HTTP ``500``)
     - Another deployment of the environment is still ``WAITING``, ``QUEUED`` or ``IN_PROGRESS``.
       Wait for it or cancel it.
   * - Changing the deployment method is refused with ``409``
     - The latest deployment of the environment is still ``WAITING``, ``QUEUED`` or
       ``IN_PROGRESS``. Wait for it or cancel it first.
   * - Agent receives ``401``
     - The agent was disabled or its token is wrong. Disable it, create a new agent and enroll
       again.
   * - Job ``FAILED`` before anything ran
     - Repository update or Vault login failed, or the environment is not in the allow-list; the
       reason is in the log.
   * - Playbook fails because the artifact is missing
     - The commit has no artifact on GitHub; the playbook fails before touching the target.
   * - Deploy button disabled for a user
     - The user has no linked TUM identity. They use *Link TUM account*.
