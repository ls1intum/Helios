=====================================
Deployment Agents (Helios Runner)
=====================================

.. contents:: Content of this document
    :local:
    :depth: 2

This guide is for administrators who set up deployment agents and run the pilot.
It explains how the **Helios Runner** deployment method works, what you have to prepare
(playbook repository, AET Vault, Keycloak), how to create and install an agent, and how to roll
the method out environment by environment.

For the design background see the System Design and Requirements documents in
``docs/design/agent-deployment/``.

Overview
--------

Every environment in Helios has a **deployment method**, chosen by an admin in the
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
       it up, updates its clone of the **playbook repository**, optionally obtains a short-lived Vault token,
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
#. The agent checks that the playbook repository sent with the job is the one configured for the
   environment, clones or updates it, logs in to Vault (only if a ``vault`` section is
   configured), runs the playbook with that clone as working directory, streams the
   output to Helios and reports ``DEPLOYMENT_SUCCESS``, ``FAILED`` or ``CANCELLED``. A Vault token is
   revoked after every run.

A job carries the environment name, the commit SHA and the **playbook location** (repository,
branch and path), which is set in Helios: a project default (*Setup Helios Runner*, playbook guide) that an
environment can override on its edit page. Helios copies the location into the deployment when it
is started, so later changes affect only new deployments. A deployment to a Helios Runner
environment without a playbook location is refused. The agent's local configuration is the
**allow-list**: it names one repository per environment, and a job whose repository differs is
rejected. A compromised Helios can therefore choose a branch and a path inside the approved
repository, but cannot make the agent run anything from another repository.

.. note::

   **Open decision.** The current design is **A**: the VM pins the repository per environment
   (chosen 2026-12-16). The alternatives are **B**: the VM allows a GitHub organisation prefix (e.g.
   ``ls1intum/``), and **C**: the VM trusts Helios. A versus B/C is to be revisited with
   Prof. Krusche (see the design document
   ``docs/superpowers/specs/2026-12-16-helios-runner-playbook-setup-design.md``).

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
       Keycloak to the TUM identity provider, agent hosts to GitHub (playbook repository,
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

- a **playbook repository** (see below),
- optionally an **AppRole** in AET Vault for each agent, created by a Vault policy administrator
  (only if the playbooks read secrets from Vault, see :ref:`agents-vault`),
- a Linux host in the AET VPN for the agents (one agent per project, see :ref:`agents-systemd`),
  with ``git`` and Ansible installed (see :ref:`agents-ansible`), the SSH keys for the target VMs,
  and network access to Helios, Vault, the target VMs and GitHub,
- repository admin permission in Helios,
- for production use: the TUM identity provider in Keycloak (see :ref:`agents-tum`).

Playbook repository
~~~~~~~~~~~~~~~~~~~~

The Ansible playbooks and the inventory live in a **playbook repository** that is separate from
every application repository (for Artemis this is the existing ``artemis-ansible`` repository).
This way, developers who can push to an application cannot change how it is deployed.

- The agent manages the clone itself. It keeps one clone per repository below ``repositories_dir``
  (``<repositories_dir>/<owner>/<name>``) and creates it on first use, so there is nothing to set up
  by hand. Before **every** job it runs ``git fetch --prune origin`` and
  ``git checkout --force --detach origin/<branch>`` for the branch sent with the job and writes the
  revision to the job log. Local changes in the clone are discarded. If this fails (or takes
  longer than five minutes), the job ends as ``FAILED`` and nothing is executed.
- A **public** repository needs no credential. For a **private** repository set ``github_token_file``
  of the environment to a file with a GitHub token that has read access to the repository. The file
  must exist and be readable by the agent user, e.g. ``/etc/helios-agent/<project>/github-token``,
  mode ``0640``, owner ``root``, group ``helios-agent-<project>``. The agent hands the token to
  ``git`` for that call only, as an ``http.https://github.com/.extraHeader`` so it is sent to
  ``github.com`` only; it is not written to the clone's configuration or to the log.
- Protect the branches that can be deployed with **branch protection and mandatory review**. Whoever
  can write to such a branch can change what is executed on the environments of the agent.
- ``git`` must be installed on the agent host and ``repositories_dir`` must be writable by the
  agent's user.
- The repository's ``ansible.cfg`` applies, because Ansible runs with the clone as working directory.

Creating an agent and enrolling it
----------------------------------

Agents are managed by repository admins and only within the caller's repository.

Setting up a Helios Runner involves three roles, in this order (*Setup Helios Runner* on the
environment list opens one in-app guide per role):

#. **Maintainer** (playbook guide): writes the playbook and sets the playbook location in Helios.
#. **Project admin** (Helios guide; an admin of the project's repository or a Helios admin): creates
   the agent and sends the VM operator the enrollment token (over a private channel), the Helios URL,
   the project name, each environment's name and inventory group, and the playbook repository and
   whether it is private.
#. **VM operator** (VM guide; for example the local ITG): installs and starts the agent with the
   enrollment token and tells the project admin when it is online.
#. **Project admin** again: checks that the agent is ``online`` and only then switches the
   environments' deployment method to Helios Runner. Switched earlier, deployments wait in the queue.

#. **Create the agent.** Use the API as a repository admin (the endpoint requires the same
   authentication as the rest of the Helios API, for example the ``Authorization`` header of a
   logged-in admin and the ``X-Repository-Id`` header):

   .. code-block:: bash

      curl -X POST https://<helios-host>/api/agents \
        -H "Authorization: Bearer <admin access token>" \
        -H "X-Repository-Id: <repository id>" \
        -H "Content-Type: application/json" \
        -d '{"name": "artemis-runner", "environmentIds": [12, 13]}'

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

   To **rotate an agent token**, replace the agent:

   1. Disable it: ``PUT /api/agents/<old-id>/enabled`` with ``{"enabled": false}``.
   2. Release its environments: ``PUT /api/agents/<old-id>/environments`` with
      ``{"environmentIds": []}``. A disabled agent still owns its environments, so assigning them
      to another agent is refused with ``409`` until this is done.
   3. Create the replacement with those environments under a **new name** (for example
      ``<project>-runner-2``): the disabled agent keeps its name, and a duplicate name is refused
      with ``409``.
   4. Re-enroll on the host: the VM operator receives the new enrollment token, removes the old
      token file (``sudo rm /var/lib/helios-agent-<project>/token``) and repeats the first start
      (enrollment file and drop-in, restart, remove both).

   Re-enabling a disabled agent does not make its old token valid again.

Choosing the deployment method of an environment
------------------------------------------------

An admin opens the environment's edit form and selects **Helios Runner** instead of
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
  ``CANCELLED``. The agent learns of the cancel with its next log request, which it sends at least
  every 5 s (an empty heartbeat while the playbook is quiet), so the cancel takes effect within about
  5 s plus the playbook's stop grace period (10 s between ``SIGTERM`` and ``SIGKILL``). Until then
  the Cancel button shows *Cancelling…* and stays disabled.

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

Every project's agent has its own file, ``/etc/helios-agent/<project>/config.yaml``, that lists
the environments of that project. An annotated example for the project ``artemis`` is shipped as
``agent/config.example.yaml``:

.. code-block:: yaml

   helios_url: https://helios.example.internal   # reachable from the AET VPN
   token_file: /var/lib/helios-agent-artemis/token  # written at registration, mode 0600
   poll_interval: 5s

   # Set it for a per-project agent; the default belongs to the single agent of helios-agent.service.
   repositories_dir: /var/lib/helios-agent-artemis/repositories  # clones live here, one per repository

   # vault: optional. Without this section no Vault login happens and jobs run without VAULT_ADDR and
   # VAULT_TOKEN (the pilot runs this way). If present, every job gets a token.
   vault:
     address: https://vault.aet.cit.tum.de
     role_id_file: /etc/helios-agent/artemis/vault-role-id        # mode 0640, root:helios-agent-artemis
     secret_id_file: /etc/helios-agent/artemis/vault-secret-id    # mode 0640, root:helios-agent-artemis

   # The allow-list: the environments of this project. The playbook (repository, branch and path) is set in Helios and sent with every
   # job; the agent runs it only if its repository is the one configured here for the environment.
   environments:
     artemis-test1.artemis.cit.tum.de:            # must equal the Helios environment name
       repository: ls1intum/artemis-ansible       # the only repository allowed for this environment
       # Only for private repositories; the file must exist and be readable by the agent:
       # github_token_file: /etc/helios-agent/artemis/github-token
       inventory: hosts                           # relative to the repository
       inventory_group: artemistest1              # passed to --limit
       timeout: 20m
     staging1.artemis.cit.tum.de:
       repository: ls1intum/artemis-ansible
       inventory: hosts
       inventory_group: artemis_staging1_nodes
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
   * - ``repositories_dir``
     - Directory for the agent's clones, one per repository (default
       ``/var/lib/helios-agent/repositories``, the state directory of ``helios-agent.service``). An
       agent per project sets ``/var/lib/helios-agent-<project>/repositories``.
   * - ``vault``
     - Optional. ``address`` (``https`` URL; ``http`` only for a loopback host) and
       ``role_id_file`` / ``secret_id_file``, the files
       holding the AppRole ``role_id`` and ``secret_id``. If the section is present, all three keys
       are required. Without it, the agent does not log in to Vault and jobs run without a Vault token.
   * - ``environments``
     - The allow-list, see below. It may be empty (``environments: {}``): the agent then registers
       and polls, but rejects every job.

Per environment:

.. list-table::
   :header-rows: 1

   * - Key
     - Meaning
   * - ``repository``
     - ``owner/name`` of the only playbook repository this environment may use.
   * - ``inventory``
     - Inventory path, relative to the repository.
   * - ``inventory_group``
     - Passed to ``--limit``.
   * - ``timeout``
     - Maximum run time of the playbook.
   * - ``github_token_file``
     - Optional, only for a private repository. File with a GitHub token (read access); it must
       exist and be readable by the agent user.

**Allow-list semantics.** A job is run only if its environment name is a key under ``environments``,
its commit SHA matches ``^[0-9a-f]{40}$``, its playbook repository equals the environment's
``repository``, and its branch and playbook path are well-formed (the path is relative and stays
inside the clone). Otherwise the agent reports the job as ``FAILED`` with a log line and executes
nothing. The key must equal the Helios environment name exactly. Nothing from a job is ever
interpreted as a command or option, and no shell is used.

**Migrating an old configuration.** The keys ``deployment_repository``, ``ansible_inventory`` and the
per-environment ``playbook`` no longer exist, and the agent refuses to start with a message that
points to the replacement: move the repository to ``repository`` and ``inventory`` of each
environment, and set the playbook path and branch in Helios.

**Validation at start-up.** The agent refuses to start if the file contains an unknown or misspelled
key (including the old keys listed above), if ``repository`` is not of the form ``owner/name``, if the
inventory path is absolute or leaves the clone, if ``inventory_group`` is empty, if a ``timeout`` is
not positive, or if a ``vault`` section is incomplete. A job that
exceeds its timeout is killed (the whole process group) and ends as ``FAILED``.

Ansible contract
~~~~~~~~~~~~~~~~

The agent runs exactly the following, with the clone as working directory:

.. code-block:: text

   ansible-playbook <playbook path from the job> -i <inventory> --limit <inventory_group> \
     -e artifact_ref=<commit sha> -e environment=<helios environment name>

The agent passes **only** ``VAULT_ADDR`` and ``VAULT_TOKEN`` in the process environment for secrets;
there is no secrets file and nothing is passed on the command line. Without a ``vault`` section
neither variable is added and the playbook runs without them. Playbooks that need a secret then read
it from a file on the agent host (the Staging 1 playbook reads its GitHub token from
``/etc/helios-agent/github-token``).

Ansible prints a warning that ``environment`` is a reserved name when it is passed with ``-e``. The
warning is harmless: playbooks should read the value as the variable ``environment`` (for example
``{{ environment }}`` or ``vars['environment']``) and must not rely on the play keyword of the same
name.

Playbooks must:

- use ``artifact_ref`` to fetch the WAR (release asset or build artifact) or the Compose
  configuration from the project's GitHub repository at that commit, and **fail before touching the
  target** if it does not exist,
- read secrets (with the ``hashi_vault`` lookup if Vault is configured, otherwise from a file on the
  agent host) and use ``no_log: true`` for tasks that handle them,
- be idempotent, update multi-node targets one node first, and exit non-zero on any failure.

The existing Artemis playbooks take ``-e artemis_version=...``. Add a thin **wrapper playbook** that
maps ``artifact_ref`` to ``artemis_version`` and imports the existing playbook; set the wrapper as the
playbook path in Helios.

.. _agents-vault:

AET Vault (optional)
--------------------

Vault is optional. Without a ``vault`` section the agent does not contact Vault and starts
``ansible-playbook`` without ``VAULT_ADDR`` and ``VAULT_TOKEN``. The pilot runs this way, because its
deployment playbooks need no secrets from Vault. Set up Vault only if a playbook reads secrets from it.

Playbooks read their secrets themselves with Ansible's ``hashi_vault`` lookup (KV version 2, mount
``artemis``; token authentication is configured in the playbook repository's ``ansible.cfg``).
The agent never reads a secret value; it only supplies a short-lived token.

Because an agent needs a non-interactive identity, every agent gets an **AppRole**:

- Create **one AppRole and one policy per tier.** The policy allows reading only that tier, for
  example ``artemis/data/test/*`` for the test and staging agent and ``artemis/data/production/*`` for
  the production agent.
- Put the ``role_id`` and ``secret_id`` into the files named in ``vault.role_id_file`` and
  ``vault.secret_id_file`` on the agent host, readable only by the agent's user (for example in
  ``/etc/helios-agent/<project>/``, mode ``0640``, owner ``root``, group ``helios-agent-<project>``).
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
- Which secrets are read is decided by the playbooks in the playbook repository, never by a job.

If the Vault login fails, the job ends as ``FAILED`` with the reason in the log and nothing is
executed.

Keys and tiers
--------------

- The **SSH key** for the target VMs lives **only on the agent host**, readable only by the agent's
  user. Helios never sees it.
- Run **one agent per project**, each as its own Linux user (``helios-agent-<project>``) with its own
  home, SSH keys, configuration and token files (see :ref:`agents-systemd`). A playbook of one
  project then cannot use the keys or tokens of another, and a long deployment of one project does
  not block the others. One agent serves all environments of its project.
- Within a project, run **one agent per tier**: a separate agent for test/staging and another for production, each
  with its own SSH key and, if Vault is used, its own AppRole and policy. A compromised test agent then cannot
  reach production.
- The production agent host is the most critical asset: install minimal software, keep it only in the
  AET VPN, forward its logs off the host, and use a separate SSH key (and Vault policy, if used).
- If the playbook repository is private, give the environment a read-only GitHub token file
  (``github_token_file``) that is readable by the agent user, e.g.
  ``/etc/helios-agent/<project>/github-token``, mode ``0640``, owner ``root``, group
  ``helios-agent-<project>``.

.. _agents-ansible:

Ansible on the agent host
-------------------------

Install Ansible once per host in a Python virtual environment that all agents share, from the
``requirements.txt`` of the deployment repository. Install the roles and collections listed in its
``requirements.yml`` as the user of the project's agent, so they end up in that agent's home, for
example::

   sudo python3 -m venv /opt/helios-agent/venv
   sudo /opt/helios-agent/venv/bin/pip install -r /opt/artemis-ansible/requirements.txt
   sudo -u helios-agent-artemis env HOME=/var/lib/helios-agent-artemis /opt/helios-agent/venv/bin/ansible-galaxy install -r /opt/artemis-ansible/requirements.yml

The agent starts ``ansible-playbook`` from its own ``PATH``. Make the venv visible to it with
``Environment=PATH=/opt/helios-agent/venv/bin:/usr/bin:/bin`` in the systemd unit (a commented example
is in ``agent/packaging/helios-agent@.service`` and ``agent/packaging/helios-agent.service``).
``ansible-galaxy`` also needs the venv's ``PATH``, or its full path as above, when you run it by
hand. Run the ``pip`` and ``ansible-galaxy`` commands again after you update the playbook repository, because the agent only updates the clone, not the
environment.

.. _agents-systemd:

Installing the agent with systemd
---------------------------------

The agent is a single static Go binary, started as ``helios-agent -config <path>``.
``helios-agent -config <path> -check-config`` only validates the configuration (exit code ``0`` or
``1``).
It needs ``git`` and ``ansible-playbook`` on the host (see :ref:`agents-ansible`).

A host runs **one agent per project**. A project is one repository in Helios: an agent serves the
environments of one repository only, so another repository needs its own registered agent, also on
the same host. ``<project>`` is a short lower-case name such as ``artemis``
(at most 19 characters, so that the user name stays within 32). Each agent has

- the system user ``helios-agent-<project>`` with the home and state directory
  ``/var/lib/helios-agent-<project>`` (mode ``0700``: token file, clones, SSH keys and
  ``~/.ssh/config``, Ansible collections),
- the configuration directory ``/etc/helios-agent/<project>`` (mode ``0750``, owner ``root``, group
  ``helios-agent-<project>``) with ``config.yaml`` (mode ``0640``) and optional token files,
- the systemd instance ``helios-agent@<project>`` of the template unit
  ``agent/packaging/helios-agent@.service``.

The in-app VM guide (*Setup Helios Runner*, step 3) shows every command; it is for the VM operator
only. The scripts ``helios-runner-setup-vm``, ``helios-runner-add-project`` and
``helios-runner-add-environment`` in ``agent/packaging/scripts`` automate these steps, see
:doc:`helios-runner-scripts`. The Helios steps (create the agent, check it is online, assign environments, switch the
deployment method) are in the Helios guide (step 2) for the project admin.
``agent/packaging/helios-agent.service`` remains for a host with a single agent (user
``helios-agent``, ``/etc/helios-agent/config.yaml``, ``/var/lib/helios-agent``).

**Once per host:**

#. Install ``git``, ``python3-venv``, ``openssh-client`` and ``curl``, and Ansible in the shared venv (see
   :ref:`agents-ansible`).
#. Install the binary to ``/usr/local/bin/helios-agent``.
#. Install the template unit ``agent/packaging/helios-agent@.service`` to ``/etc/systemd/system/``. If
   Ansible lives in a virtual environment, uncomment and adapt its ``Environment=PATH=...`` line.
#. Create ``/etc/helios-agent`` with mode ``0755``, owner ``root:root``, so that every agent can
   enter it; the files of each project go into its subdirectory.

**Once per project** (a new project on an existing host repeats only this part):

#. Create the system user:
   ``useradd --system --home-dir /var/lib/helios-agent-<project> --create-home --shell /usr/sbin/nologin helios-agent-<project>``.
#. Install the project's Ansible collections as that user (see :ref:`agents-ansible`), create its SSH
   keys and ``~/.ssh/config`` in its home, and accept the host keys of the target VMs as that user
   (``sudo -u helios-agent-<project> env HOME=/var/lib/helios-agent-<project> ...``).
#. Create ``/etc/helios-agent/<project>`` (mode ``0750``, ``root:helios-agent-<project>``), copy
   ``agent/config.example.yaml`` to ``/etc/helios-agent/<project>/config.yaml`` (mode ``0640``) and
   adapt it (see :ref:`agents-config`): ``token_file`` is
   ``/var/lib/helios-agent-<project>/token`` and ``repositories_dir`` is
   ``/var/lib/helios-agent-<project>/repositories``. The agent creates its clones itself. For a
   private playbook repository, add ``/etc/helios-agent/<project>/github-token`` (mode ``0640``,
   ``root:helios-agent-<project>``).
#. For the **first start only**, provide the enrollment token from the project admin (who created
   the agent in Helios with the project's environments, named ``<project>-runner``) to the service
   in a file only root can read, ``/etc/helios-agent/<project>/enrollment.env`` (mode ``0600``,
   ``root:root``)::

      HELIOS_ENROLLMENT_TOKEN=enr-<token from the create call>

   and reference it with a drop-in (``systemctl edit helios-agent@<project>``)::

      [Service]
      EnvironmentFile=/etc/helios-agent/<project>/enrollment.env

   Do not put the token into the drop-in with ``Environment=``: every local user can read it with
   ``systemctl show -p Environment``.
#. Run ``systemctl daemon-reload && systemctl enable --now helios-agent@<project>``, check
   ``journalctl -u helios-agent@<project>`` for the registration, then **remove the drop-in and the
   file** (``rm -r /etc/systemd/system/helios-agent@<project>.service.d
   /etc/helios-agent/<project>/enrollment.env``), run ``systemctl daemon-reload``
   and restart. The token file now holds the agent's own token.
#. Tell the project admin that the agent is running. They verify in Helios (``GET /api/agents``)
   that it is ``online`` and then switch the environments to Helios Runner.

To add an environment to a project later, the project admin assigns it with
``PUT /api/agents/{id}/environments`` (the list replaces the current one) and sends the VM operator
its name and inventory group. The VM operator gives the agent access to the new servers, adds the
environment to ``/etc/helios-agent/<project>/config.yaml``, runs
``systemctl restart helios-agent@<project>`` and tells the project admin, who then switches the
environment.

Operations:

- Collect the journald log of the agent in the central log system.
- Upgrade by replacing the binary while the agents are idle and restarting them
  (``systemctl restart 'helios-agent@*'``); all agents of a host share the binary. A job interrupted by a restart is set to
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

The pilot covers two existing environments of different target types. Their playbooks are the
Helios Runner wrappers from `ls1intum/artemis-ansible#148
<https://github.com/ls1intum/artemis-ansible/pull/148>`_, which take ``artifact_ref``:

.. list-table::
   :header-rows: 1

   * - Environment
     - Type
     - Playbook path (set in Helios)
     - Inventory group
   * - ``artemis-test1.artemis.cit.tum.de``
     - Docker Compose
     - ``playbooks/helios-runner/artemis-tests-deploy.yml``
     - ``artemistest1``
   * - ``staging1.artemis.cit.tum.de``
     - VM (WAR on several nodes)
     - ``playbooks/helios-runner/artemis-staging1-deploy.yml``
     - ``artemis_staging1_nodes``

The pilot runs **without Vault**: the deployment playbooks need no secrets from it, so the
configuration has no ``vault`` section.

**Prerequisites**

#. `ls1intum/artemis-ansible-collection#310 <https://github.com/ls1intum/artemis-ansible-collection/pull/310>`_
   is merged, and its ``artemis-docker.sh`` is rolled out to Test Server 1. Someone with Vault access
   (for example the Artemis team) must do this, because the setup playbook needs secrets.
#. #148 is merged into the playbook repository.

**Platform setup (once)**

#. Create or reuse the playbook repository and set up branch protection. The pilot uses the public
   ``ls1intum/artemis-ansible``; the agent clones it itself via HTTPS and needs no credential.
#. Install Ansible in a venv (see :ref:`agents-ansible`) and put it on the ``PATH`` of the unit.
#. Put a read-only GitHub token (``actions:read`` on ``ls1intum/Artemis``) into
   ``/etc/helios-agent/github-token``, readable only by the agent's user (mode ``0600`` owned by it,
   or mode ``0640``, owner ``root``, group ``helios-agent-artemis``). The Staging 1 playbook reads
   it from this path.
#. Set up the agent host, set up the agent of the project ``artemis`` (``helios-agent@artemis``),
   write its ``config.yaml`` with both environments, create the agent in Helios with both
   environments, enroll it and check that it is online.
#. In Helios, open *Setup Helios Runner* and set the project's default playbook (repository, branch
   and path); an environment that needs another playbook overrides it on its edit page.
#. ``helios.deployment.require-tum`` may be ``false`` for the pilot.

**For each environment**

#. The playbook exists in the playbook repository and takes ``artifact_ref`` (for the pilot, the
   playbooks of #148).
#. Check what the environment's current GitHub workflow does around ``ansible-playbook`` -- secrets,
   variables, database migrations -- and reproduce it in the playbook.
#. Its secrets are available to the playbook: in files on the agent host, or, if Vault is used, under
   the tier's path with a policy that can read them.
#. In Helios, set the deployment method of the environment to **Helios Runner** (a deployment is
   refused while neither the project default nor the environment has a playbook).
#. Verify:

   - **Deploy:** a deployment goes *queued*, *in progress*, *success* with a live log, and the log
     names the playbook repository revision. The progress shows *Pre-deployment* while the agent
     updates its clone and *Deployment* while the playbook runs; the time estimates
     come from earlier Helios Runner deployments of the environment.
   - **Cancel:** cancelling a running deployment stops the playbook and ends in ``CANCELLED``.
   - **Approval:** with required reviewers (explicit users), nothing starts before approval, and a
     decline cancels.
   - **Offline tag:** stop the agent and check that the environment shows *Agent offline*; stop it
     during a run and check that the deployment ends as ``FAILED`` within ``helios.agent.silent-after``
     and the environment is released.
   - **Rejection:** a job for an unknown environment or with a malformed SHA runs nothing; a disabled
     agent is refused.
   - **Secrets:** the GitHub token file reaches the Staging 1 playbook and its value appears neither
     in the job, in Helios nor in the log. If Vault is configured, the same holds for the Vault token.
   - **Changed playbook:** commit a change to the playbook repository and check that the next job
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
     - The agent was disabled or its token is wrong. Replace it as described under rotating an
       agent token: disable it, release its environments, then create a new agent and enroll again.
   * - Job ``FAILED`` before anything ran
     - Repository update failed, the Vault login failed (if configured), or the environment is not in the allow-list; the
       reason is in the log.
   * - Playbook fails because the artifact is missing
     - The commit has no artifact on GitHub; the playbook fails before touching the target.
   * - Deploy button disabled for a user
     - The user has no linked TUM identity. They use *Link TUM account*.
