=====================
Keycloak Setup
=====================

This guide shows how to run Keycloak locally (via Docker Compose), create a new realm from scratch (or skip straight to configuration if you already have one), configure GitHub as an identity provider, create application and clients, and finally export your realm to JSON for reuse.

Prerequisites
-------------

* A GitHub account with permission to create a GitHub OAuth App (or a GitHub App).
* Docker and Docker Compose installed locally.

Environment Variables
-------------------------

.. code-block:: bash

   # PostgreSQL
   POSTGRES_DB=helios
   POSTGRES_USER=helios
   POSTGRES_PASSWORD=helios

   # Keycloak Admin Account
   KEYCLOAK_ADMIN=admin
   KEYCLOAK_ADMIN_PASSWORD=admin
   KC_HOSTNAME=localhost


Docker Compose Configuration
----------------------------

.. code-block:: yaml

   version: '3.9'

   services:
     postgres:
       image: postgres:19.0-alpine
       environment:
         - POSTGRES_DB=${POSTGRES_DB}
         - POSTGRES_USER=${POSTGRES_USER}
         - POSTGRES_PASSWORD=${POSTGRES_PASSWORD}
       ports:
         - '5432:5432'
       volumes:
         - db-data:/var/lib/postgresql/data
       command: >
         bash -c "
         set -m
         docker-entrypoint.sh postgres &
         until pg_isready -h localhost -p 5432 --timeout=0; do
            echo 'Waiting for Postgres to be ready...';
            sleep 1;
         done;
         psql -v ON_ERROR_STOP=1 -U ${POSTGRES_USER} -tc \"SELECT 1 FROM pg_database WHERE datname = 'keycloak'\" \
            | grep -q 1 || psql -U ${POSTGRES_USER} -c \"CREATE DATABASE keycloak;\"
         fg %1
         "
       networks:
         - helios-network

     keycloak:
       image: quay.io/keycloak/keycloak:26.1.3
       container_name: keycloak
       environment:
         KEYCLOAK_ADMIN: ${KEYCLOAK_ADMIN}
         KEYCLOAK_ADMIN_PASSWORD: ${KEYCLOAK_ADMIN_PASSWORD}
         KC_DB: postgres
         KC_DB_URL_HOST: postgres
         KC_DB_USERNAME: ${POSTGRES_USER}
         KC_DB_PASSWORD: ${POSTGRES_PASSWORD}
         KC_HOSTNAME: ${KC_HOSTNAME}
       ports:
         - '8081:8081'
       depends_on:
         - postgres
       # If you have an existing realm JSON, mount it here; otherwise skip the volume and import flags
       # volumes:
       #   - ./helios-example-realm.json:/opt/keycloak/data/import/helios-example-realm.json:ro
       command: start-dev --http-port=8081 --features="token-exchange,admin-fine-grained-authz"
       networks:
         - helios-network

   volumes:
     db-data:

   networks:
     helios-network:
       name: helios-network

Setup Steps
-----------

1. Start Docker Compose
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

From the directory containing docker-compose.yml and .env, run:

.. code-block:: bash

   docker compose up --build

#. PostgreSQL will initialize and create the keycloak database.
#. Keycloak (in dev mode) will start on port 8081.
#. Wait until logs show:

.. code-block:: bash

   Started Keycloak in development mode (boot time: X seconds)

2. Open the Keycloak Admin Console
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

#. Access the Keycloak Admin Console at ``http://localhost:8081/admin``
#. Log in with the admin credentials you set in ``.env``
#. Create a new realm from: ``Manage Realms`` -> ``Create Realm``

.. warning::

   If you already have a realm, you can skip from here and continue from step 7.

.. raw:: html

   <a href="../../_static/images/keycloak/create-realm.png" target="_blank">
     <img src="../../_static/images/keycloak/create-realm.png" alt="Create Realm" style="height: 512px;" />
   </a>  


3. Connecting Keycloak to GitHub App
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

Go back to the Github App created in prevous section (Setup Guide)

- Add a callback URL:

  - Local development: ``http://localhost:4200/realms/helios-test/broker/github/endpoint``
  - Production: ``https://yourdomain.com/realms/helios-test/broker/github/endpoint`` (replace with your actual domain, such as ``helios.aet.cit.tum.de``)

- Go to you GitHub App that we created in `Creating a GitHub App <setup.html#creating-a-github-app>`_ and create and note down the **Client ID** and **Client Secret**.


4. Add GitHub as an Identity Provider in Keycloak
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

1. Go to ``Identity Providers``
2. Choose ``GitHub``
3. Add Display Name: ``GitHub``
4. Add the **Client ID** and **Client Secret** you noted down in the previous step.

.. raw:: html

   <a href="../../_static/images/keycloak/add-github-idp.png" target="_blank">
     <img src="../../_static/images/keycloak/add-github-idp.png" alt="Add GitHub as an Identity Provider" style="height: 512px;" />
   </a>

5. Scopes: ``read:user`` workflow
6. Enable **Store Tokens** (so Keycloak retains the GitHub access token).
7. Click ``Save``
8. Add a Protocol Mapper:

  - With this mapper, the generated Keycloak JWT will include the GitHub user ID as a user attribute, which can be used to link Keycloak users with their GitHub accounts in our ``application-server``.

.. raw:: html

   <a href="../../_static/images/keycloak/add-github-idp-mapper.png" target="_blank">
     <img src="../../_static/images/keycloak/add-github-idp-mapper.png" alt="Add GitHub as an Identity Provider" style="height: 512px;" />
   </a>



5. Creating the Client
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

#. Go to ``Clients`` -> ``Create Client``
#. Add Client ID: ``helios-example``
#. Add Root URL: ``http://localhost:4200`` (or your domain)
#. Add Valid Redirect URIs: ``http://localhost:4200/*`` (or your domain)
#. Add Valid Post Logout Redirect URIs: ``http://localhost:4200/*`` (or your domain)
#. Add Web Origins: ``*``
#. Add Admin URL: ``http://localhost:4200`` (or your domain)


6. Adding Mappers to the Client
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

#. Go to the ``Clients`` -> previously created client (``helios-example``)
#. Go to the ``Client Scopes``
#. Select the relevant scope
#. Add Mapper -> By configuration -> ``User Attribute``
#. Add following: 

.. raw:: html

   <a href="../../_static/images/keycloak/add-mapper.png" target="_blank">
     <img src="../../_static/images/keycloak/add-mapper.png" alt="Add Mapper" style="height: 512px;" />
   </a>


7. Exporting the realm
~~~~~~~~~~~~~~~~~~~~~~

1. Go to ``Realm Settings`` -> ``Actions`` -> ``Partial Export``:

.. raw:: html

   <a href="../../_static/images/keycloak/export-realm.png" target="_blank">
     <img src="../../_static/images/keycloak/export-realm.png" alt="Export Realm" style="height: 512px;" />
   </a>

2. Click ``Export``

Now you can use the exported ``realm.json`` file to import it into your Keycloak instance.
Uncomment the volume in the ``docker-compose.yml`` file and mount the ``realm.json`` file to the container.



.. _keycloak-tum-identity:

TUM Identity (Agent Environments)
---------------------------------

Deploying to an environment whose deployment method is ``AGENT`` (and cancelling or approving
deployments there) requires a **linked TUM identity**, so a GitHub account that was never linked
cannot deploy there. Users still log in with GitHub. They link a TUM account once through Keycloak's
application-initiated account linking (``kc_action=idp_link:<alias>``); the client offers a
*Link TUM account* button next to *Deploy* for this.

How it fits together:

- The realm has an OpenID Connect identity provider with alias ``tum``. It is **link only** and
  hidden on the login page, so nobody can log in, or create a Helios user, through it.
- A *Hardcoded Role* mapper (sync mode ``FORCE``) on that provider grants the realm role ``tum``
  when a TUM account is linked. The role is stored on the user and appears in
  ``realm_access.roles`` of every token issued afterwards.
- The application server maps the realm role ``tum`` to the authority ``ROLE_TUM``
  (``GitHubJwtAuthenticationConverter``) and requires it, in addition to the repository role, for
  agent environments. ``GET /api/user-permissions/tum`` tells the client whether the identity is
  required and linked, and which identity provider alias to link.
- After a successful link the client refreshes the token so the new role is used right away.

.. important::

   The ``tum`` role persists on the Keycloak user. Once an account is linked, a login with GitHub
   credentials alone also carries ``ROLE_TUM``, so a stolen GitHub credential of a linked user can
   still deploy to agent environments. Requiring a step-up (a session authenticated through the
   ``tum`` identity provider) is an open design decision that must be settled before production.

Application server properties:

.. list-table::
   :header-rows: 1

   * - Property
     - Default
     - Meaning
   * - ``helios.deployment.require-tum``
     - ``true``
     - Require ``ROLE_TUM`` for agent environments. Set to ``false`` only during a pilot.
   * - ``helios.deployment.tum-idp-alias``
     - ``tum``
     - Alias of the TUM identity provider in Keycloak, used by the client for linking.

The example realm (``helios-example-realm.json``) contains the ``tum`` realm role, the identity
provider and the mapper. Its issuer, endpoints, client ID and client secret are placeholders
(``CHANGE_ME``); the real values are configured in the deployed Keycloak only and are never
committed.

.. note::

   Unlinking the TUM account does **not** remove the ``tum`` realm role (Keycloak mappers only
   add it). To revoke deploy access to agent environments, remove the ``tum`` role from the user
   under ``Users`` -> user -> ``Role mapping`` as well.

Trying it locally without a TUM account
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

A second realm in the local Keycloak can stand in for TUM:

#. Create a realm ``fake-tum`` with a user (set a non-temporary password, an email and first and
   last name so no profile update is required).
#. In ``fake-tum`` create a confidential client ``helios-broker`` with standard flow enabled and
   the valid redirect URI ``http://localhost:8081/realms/helios-example/broker/tum/endpoint``
   (adjust host and port to your Keycloak). Note its client secret.
#. In ``helios-example`` open ``Identity Providers`` -> ``tum`` and replace the placeholders:
   issuer ``http://localhost:8081/realms/fake-tum``, authorization URL
   ``.../realms/fake-tum/protocol/openid-connect/auth``, token URL
   ``.../realms/fake-tum/protocol/openid-connect/token``, JWKS URL
   ``.../realms/fake-tum/protocol/openid-connect/certs``, client ID ``helios-broker`` and its
   secret. Keycloak calls the token URL itself, so the host must resolve to Keycloak both from
   your browser and from inside the container (``localhost`` works when the container listens on
   the same port it publishes).
#. Log in to Helios with GitHub, open an agent environment and click *Link TUM account*. Confirm
   the linking prompt in Keycloak and log in as the ``fake-tum`` user.

Check the result:

- ``Users`` in ``helios-example`` still lists **one** user for you (the link attached to the
  existing user); its ``Identity provider links`` tab shows ``tum``.
- ``Role mapping`` of that user contains ``tum``, and the Deploy button of agent environments is
  enabled again. ``GET /api/user-permissions/tum`` returns ``"linked": true``.


Custom Keycloak Image (Helios Theme)
------------------------------------

We build Keycloak from our own ``Dockerfile`` under ``keycloakify/`` directory in our monorepo, which runs keycloakify to compile a React‐based custom “Helios” login theme and places it into ``/opt/keycloak/providers/``. In ``docker-compose.yml``, the keycloak service is defined with ``build: context: ./keycloakify``, and we set ``KC_THEME=helios-login`` so that Keycloak serves our branded “Helios” login page instead of the default.



Troubleshooting
---------------

If you encounter issues:

**1. Postgres not ready**:

- Compose's ``pg_isready`` loop retries indefinitely. Check logs:

.. code-block:: bash

   docker-compose logs -f postgres

**2. Admin login fails**:

- Ensure ``KEYCLOAK_ADMIN`` / ``KEYCLOAK_ADMIN_PASSWORD`` match both ``.env`` and your login attempt.
- To reset, delete the Keycloak volume and restart.

**3. GitHub “Redirect URI mismatch”**:

- In Github App settings, verify the callback URL matches the one in Keycloak.
- In Keycloak’s ``Identity Providers`` → ``GitHub`` → ``Settings``, confirm **Client ID** and **Client Secret**.

**4. Realm import errors**:   

- Check that the mounted JSON is valid and readable under ``/opt/keycloak/data/import/``.
- View errors in Keycloak logs.




For additional information, refer to the `Keycloak documentation <https://www.keycloak.org/documentation>`_.
