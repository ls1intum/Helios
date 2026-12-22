=====================================
Helios Runner setup scripts
=====================================

.. contents:: Content of this document
    :local:
    :depth: 1

Three scripts in ``agent/packaging/scripts`` do the VM operator's part of the Helios Runner setup on
an Ubuntu VM: the steps of the in-app VM guide (*Setup Helios Runner*, step 3) and of
:ref:`agents-systemd`, which describe them by hand. All scripts run as root (``sudo``), can be run
again safely, and accept ``--help`` and ``--dry-run`` (prints every action without changing
anything).

Copy the files to the VM
------------------------

Build the binary in the ``agent`` directory of the Helios repository and copy it, the scripts and
the systemd template into one directory on the VM:

.. code-block:: bash

   CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o dist/helios-agent-linux-amd64 ./cmd/helios-agent
   ssh <vm-host> mkdir -p helios-runner
   scp packaging/scripts/helios-runner-* packaging/helios-agent@.service <vm-host>:helios-runner/
   scp dist/helios-agent-linux-amd64 <vm-host>:helios-runner/helios-agent

The directory then holds ``helios-agent``, ``helios-agent@.service``, ``helios-runner-setup-vm``,
``helios-runner-add-project``, ``helios-runner-add-environment`` and ``helios-runner-common.sh``.

Once per VM: ``helios-runner-setup-vm``
---------------------------------------

.. code-block:: bash

   cd helios-runner
   sudo ./helios-runner-setup-vm --binary ./helios-agent

It installs ``git``, ``python3-venv``, ``openssh-client`` and ``curl``, Ansible in ``/opt/helios-agent/venv``,
the binary as ``/usr/local/bin/helios-agent``, the template ``helios-agent@.service`` (with the venv
on ``PATH``), creates ``/etc/helios-agent`` and installs the scripts into ``/usr/local/sbin``. It
ends with the version of the agent. Run it again with a new binary to upgrade; it tells you to
restart running Helios Runners.

Once per project: ``helios-runner-add-project``
-----------------------------------------------

Use the values of the project admin's handover:

.. code-block:: bash

   sudo helios-runner-add-project --project artemis --helios-url https://helios.aet.cit.tum.de \
        --repository ls1intum/artemis-ansible [--branch main] [--private]

It asks for the one-time **enrollment token** (``enr-…``) and, with ``--private``, for a GitHub
token with read access to the playbook repository only, which it checks against GitHub before it
changes anything (a token that cannot read the repository is not kept; ``--replace-github-token``
asks for a new one on a later run). The input is hidden; tokens are never accepted as arguments. It creates the user ``helios-agent-<project>``, writes
``/etc/helios-agent/<project>/config.yaml`` (still without environments, so the runner rejects
every job), installs the Ansible collections of the repository's ``requirements.yml``, starts
``helios-agent@<project>`` with the enrollment token (in a file only root can read), waits for the
registration (at most 60 s), removes the file and restarts the service. If the registration fails,
it disables the service; run the script again with a new enrollment token. When it reports
``Helios Runner <project> is registered and running``, tell the project admin.

Per environment: ``helios-runner-add-environment``
--------------------------------------------------

For each environment of the handover (name and inventory group) and the servers it deploys to:

.. code-block:: bash

   sudo helios-runner-add-environment --project artemis --environment artemis-test1.artemis.cit.tum.de \
        --inventory-group artemistest1 --host artemis-test1.artemis.cit.tum.de --ssh-user deploy

Optional: ``--host`` again for more servers, ``--repository`` (default: the one of
``helios-runner-add-project``), ``--inventory`` (default ``hosts``), ``--timeout`` (default
``20m``) and ``--replace`` to change an existing environment. It creates an SSH key and a
``~/.ssh/config`` entry per server for the runner's user, adds the environment to
``config.yaml``, checks the file with the agent and restarts the runner. While a deployment of the
project is running it does not restart (a restart would interrupt it) and tells you to run
``sudo systemctl restart helios-agent@<project>`` later; ``--restart-now`` restarts anyway.

Send each printed public key to whoever manages that server. Once they have installed it, check
SSH (accepting the server's host key) and the service:

.. code-block:: bash

   sudo helios-runner-add-environment --check --project artemis --environment artemis-test1.artemis.cit.tum.de

When every line says ``OK``, tell the project admin, who checks it in Helios and runs a test
deployment.
