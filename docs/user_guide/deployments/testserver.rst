=================
Helios User Guide
=================

Overview
--------
Helios is a deployment management tool that simplifies the process of deploying pull requests and branches to your environments. This guide walks you through the basic deployment workflow.

Prerequisites
--------------
- GitHub account with access to the repository
  (should have at least **WRITE** permissions)
- Available GitHub environments
  (configured in the repository’s **Settings > Environments** section)

Deployment Workflow
--------------------


1. Repository Selection
~~~~~~~~~~~~~~~~~~~~~~~~
.. raw:: html

   <p>
     Select the repository you want to deploy from the
     <a href="https://helios.aet.cit.tum.de" target="_blank" rel="noopener noreferrer">
       Helios home page
     </a>.
   </p>

.. raw:: html

   <a href="../../../_static/images/user_guide/select-repo.png" target="_blank">
     <img src="../../../_static/images/user_guide/select-repo.png" alt="Repository selection screen" style="height: 512px;" />
   </a>
   

2. Authentication
~~~~~~~~~~~~~~~~~~
- Log in with your GitHub account.

.. raw:: html

   <a href="../../../_static/images/user_guide/login.png" target="_blank">
     <img src="../../../_static/images/user_guide/login.png" alt="Login with GitHub" style="height: 512px;" />
   </a>
   
   
.. raw:: html

   <a href="../../../_static/images/user_guide/login-gh.png" target="_blank">
     <img src="../../../_static/images/user_guide/login-gh.png" alt="GitHub authentication" style="height: 512px;" />
   </a>
   

3. Pull Request Selection
~~~~~~~~~~~~~~~~~~~~~~~~~~
- Choose the pull request or branch you want to deploy.

.. raw:: html

   <a href="../../../_static/images/user_guide/select-pr.png" target="_blank">
     <img src="../../../_static/images/user_guide/select-pr.png" alt="Pull request table screen" style="height: 512px;" />
   </a>

.. raw:: html

   <a href="../../../_static/images/user_guide/open-pr.png" target="_blank">
     <img src="../../../_static/images/user_guide/open-pr.png" alt="Pull request details screen" style="height: 512px;" />
   </a>
   
.. raw:: html

   <div class="admonition note">
     <p class="admonition-title">Note</p>
     <p>
       If your repository has a build workflow that must complete before deployment can start, please wait for it to finish.
     </p>
     <p>
       For example, in the
       <a href="https://github.com/ls1intum/Artemis" target="_blank" rel="noopener noreferrer">
         Artemis
       </a>
       repository, deployments for PRs and default branches rely on the <strong>build workflow</strong> completing successfully before the deployment can start. For other branches deployed directly to test servers, the build may be triggered <em>during</em> deployment. Therefore, deployments of non-default branches (not part of a PR to the default branch) may take more time.
     </p>
     <a href="../../../_static/images/user_guide/build-workflow-status.png" target="_blank">
       <img src="../../../_static/images/user_guide/build-workflow-status.png" alt="GitHub build workflow status example" style="height: 512px;" />
     </a>
   </div>


4. Deployment Initiation
~~~~~~~~~~~~~~~~~~~~~~~~~
- Click the deploy button to start the deployment process.

.. raw:: html

   <a href="../../../_static/images/user_guide/deploy.png" target="_blank">
     <img src="../../../_static/images/user_guide/deploy.png" alt="Deploy button and options" style="height: 512px;" />
   </a>
   


- The deployment enters a pending state. This is the initial phase that begins immediately after you click deploy.

During this phase, Helios may:

- Check whether a successful build for the selected branch or commit already exists.
- Run the build pipeline before proceeding to the actual deployment.
- Wait for approval from the required reviewers.
- Wait in the runner's queue until the agent picks up the job.

Depending on the repository setup, this phase may take varying amounts of time.

.. raw:: html

   <a href="../../../_static/images/user_guide/deployment-pending.png" target="_blank">
     <img src="../../../_static/images/user_guide/deployment-pending.png" alt="Deployment pending status" style="height: 512px;" />
   </a>


- The deployment moves to the in-progress state during active deployment.

.. raw:: html

   <a href="../../../_static/images/user_guide/deployment-in-progress.png" target="_blank">
     <img src="../../../_static/images/user_guide/deployment-in-progress.png" alt="Deployment progress status" style="height: 512px;" />
   </a>

- Once deployment is complete, the deployment should display a green check mark indicating success, and the server's status should also appear as healthy.

.. raw:: html

   <a href="../../../_static/images/user_guide/deployment-success.png" target="_blank">
     <img src="../../../_static/images/user_guide/deployment-success.png" alt="Successful deployment with green check" style="height: 512px;" />
   </a>

5. Unlock the environment once you finish testing.
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

.. raw:: html

   <a href="../../../_static/images/user_guide/unlock.png" target="_blank">
     <img src="../../../_static/images/user_guide/unlock.png" alt="Unlock test environment" style="height: 512px;" />
   </a>


Troubleshooting
----------------

Deployment is refused or stays queued
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

Deployments always run through the Helios Runner. Check the environment first:

- A grey **No Helios Runner** tag means the project has no runner yet. A maintainer sets it up under *Environments* → *Setup Helios Runner*.
- A red **Agent offline** tag means the runner is not running. Your deployment stays queued until it is back.
- If the deploy button is disabled, you may need to link your TUM account.

If Helios itself is unavailable, there is no manual fallback through GitHub Actions. Ask in the support channel below.

Helios Runner
-------------
Every deployment is run by an agent (the **Helios Runner**) inside the AET network, using the
project's Ansible playbook. For you, as a developer, this means:

- You need a **linked TUM identity** in addition to your repository permissions. If it is
  missing, Helios explains why the deploy button is disabled and offers *Link TUM account*.
- Approvals are given in Helios, and the log of the deployment is shown live (write permission
  required).
- If the agent is not running, the environment shows an **Agent offline** tag. Your deployment
  stays queued until the agent is back.
- You can cancel a waiting, queued or running deployment from Helios.
- Reviewers get an *approval needed* email, and you get a *deployment failed* email if your
  deployment fails.

Administrators find the setup in :doc:`../../admin/agents`.

Support
-------
For assistance:

.. raw:: html

   <ul>
     <li>
       Join the
       <a href="https://ls1tum.slack.com/archives/C08BPLNT8FL" target="_blank" rel="noopener noreferrer">
         Helios Support Slack channel
       </a>
     </li>
     <li>
       Report issues or bugs via the
       <a href="https://github.com/ls1intum/Helios/issues/new/choose" target="_blank" rel="noopener noreferrer">
         GitHub issue tracker
       </a>
     </li>
   </ul>