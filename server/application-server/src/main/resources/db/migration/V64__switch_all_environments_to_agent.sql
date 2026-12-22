-- Helios 2.0.0: every deployment runs on the Helios Runner. GITHUB stays a valid value of the
-- deployment_method columns so historical rows keep loading; no column or table is dropped.

-- Every environment is deployed by a Helios Runner from now on, including new ones.
UPDATE public.environment
SET deployment_method = 'AGENT'
WHERE deployment_method <> 'AGENT';

ALTER TABLE public.environment
    ALTER COLUMN deployment_method SET DEFAULT 'AGENT';

ALTER TABLE public.helios_deployment
    ALTER COLUMN deployment_method SET DEFAULT 'AGENT';

-- Open approvals of GitHub deployments can no longer be acted on: archive them as EXPIRED, the
-- state Helios uses for approvals that can no longer be acted on.
UPDATE public.deployment_approval_request dar
SET state = 'EXPIRED',
    responded_at = NOW(),
    failure_reason = 'The GitHub deployment method was retired in Helios 2.0.0.'
FROM public.helios_deployment hd
WHERE dar.helios_deployment_id = hd.id
  AND hd.deployment_method = 'GITHUB'
  AND dar.state IN ('PENDING', 'FAILED_AT_GITHUB');

-- GitHub deployments still in flight will never be updated again: mark them UNKNOWN so they do
-- not block a redeploy or an unlock of their environment.
UPDATE public.helios_deployment
SET status = 'UNKNOWN',
    status_updated_at = NOW(),
    updated_at = NOW()
WHERE deployment_method = 'GITHUB'
  AND status IN ('WAITING', 'QUEUED', 'IN_PROGRESS');
