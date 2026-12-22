-- Where the Ansible playbook of a Helios Runner deployment lives (GitHub repository, branch and
-- path): the project default on the repository settings, an optional per-environment override,
-- and a snapshot on each deployment so a later change does not alter a queued job.
ALTER TABLE public.repository_settings
    ADD COLUMN playbook_repository VARCHAR(200),
    ADD COLUMN playbook_branch VARCHAR(255),
    ADD COLUMN playbook_path VARCHAR(500);

ALTER TABLE public.environment
    ADD COLUMN playbook_repository VARCHAR(200),
    ADD COLUMN playbook_branch VARCHAR(255),
    ADD COLUMN playbook_path VARCHAR(500);

ALTER TABLE public.helios_deployment
    ADD COLUMN playbook_repository VARCHAR(200),
    ADD COLUMN playbook_branch VARCHAR(255),
    ADD COLUMN playbook_path VARCHAR(500);
