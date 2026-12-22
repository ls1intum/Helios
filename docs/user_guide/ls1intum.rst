===============================
Repository Integration Guide
===============================

This documentation is for repository admins/maintainers who want to set up Helios for their GitHub repositories.
Steps explain how to configure your GitHub repository, install the Helios GitHub app, configure Helios settings, and trigger deployments.

1. **Define Your Environments**:

  - Navigate to your GitHub repository settings.
  - Open the "Environments" section.
  - Create your environments (e.g., `staging`, `production`, `test-server1`, `test-server2`, etc.).

2. **Set up the Helios Runner**:

Helios deploys through the **Helios Runner**: an agent inside the AET network picks up each deployment and runs your Ansible playbook over SSH. You do not need a GitHub Actions workflow with a ``workflow_dispatch`` trigger for deployments.

  - Write an Ansible playbook for your environments and keep it in a repository. It receives the commit to deploy as ``artifact_ref``.
  - In Helios, open **Environments** and click **Setup Helios Runner**. The guide there shows how to create the agent, sets the project's default playbook (repository, branch and path) and gives your VM operator the commands for installing the agent. An environment can override the playbook on its edit page.
  - Deploying requires a linked TUM account (*Link TUM account* next to *Deploy*).

  An environment of a project without a runner shows a grey **No Helios Runner** tag, an offline runner a red **Agent offline** tag. Administrators find the details in :doc:`../admin/agents`.

  Required reviewers still come from the GitHub environment protection rules (explicit users, not teams), but approvals are given in Helios.

3. **Install the GitHub App**:

  - Installation URL: https://github.com/apps/helios-aet
  - If you are a repository admin/maintainer and cannot install the app directly, please reach out to one of the organization admins and request the installation of this app into your repository.

4. **Verify Installation**:

  - Ensure the Helios app appears in your repository's installed apps:
    ``https://github.com/ls1intum/<REPO_NAME>/settings/installations``

5. **Configure Project Settings (Helios)**:

  - Access the Helios dashboard: https://helios.aet.cit.tum.de
  - Locate your repository in the repository list and select it
  - Navigate to project settings (Admin/maintainer access required)
  - Configure essential settings:

    - Create workflow groups for logical grouping in PR/Branch views
    - Adjust default lock reservation/expiration times

6. **Configure Environment Settings (Helios)**:

   - In your repository's Helios dashboard:
   - Go to environments page
   - Edit an environment (Admin/maintainer access required)
   - Configure environment parameters:

     * Update server URL
     * Optionally override the project's default playbook
     * Set environment type
     * Set up status checks:


       - HTTP Status Check (GET request with status validation)
       - Custom Status Check (GET request with body validation, e.g., ``https://artemis-test2.artemis.cit.tum.de/management/info``): This option requires the endpoint to return a specific output format for validation.
     * Override lock settings for specific environments

.. raw:: html

   <br>

1. **Trigger a Deployment**:

  - In your repository's Helios dashboard:
  - Go to the CI/CD page
  - Select a PR or branch
  - Click on the ``Deploy`` button

