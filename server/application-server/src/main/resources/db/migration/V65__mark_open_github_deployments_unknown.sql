-- Helios 2.0.0 stops ingesting GitHub deployments, so open rows of the deployment table will never
-- be updated again. Mark them UNKNOWN so they no longer show an active deployment for their
-- environment. The rows stay for history.
UPDATE public.deployment
SET state = 'UNKNOWN'
WHERE state IN ('PENDING', 'WAITING', 'QUEUED', 'IN_PROGRESS');
