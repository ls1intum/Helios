-- Each deployment remembers how it is executed, so switching an environment's deployment method
-- never reclassifies a deployment that is already in flight.
ALTER TABLE public.helios_deployment
    ADD COLUMN deployment_method VARCHAR(20) NOT NULL DEFAULT 'GITHUB';

-- Existing agent deployments: claimed by an agent, or created for an agent environment and never
-- linked to a GitHub deployment or workflow run.
UPDATE public.helios_deployment hd
SET deployment_method = 'AGENT'
WHERE hd.agent_id IS NOT NULL
   OR (hd.deployment_id IS NULL
       AND hd.workflow_run_id IS NULL
       AND hd.environment_id IN (
           SELECT e.id FROM public.environment e WHERE e.deployment_method = 'AGENT'));
