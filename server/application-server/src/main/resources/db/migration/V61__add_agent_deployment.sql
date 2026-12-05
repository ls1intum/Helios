-- Helios Runner: agents that execute deployments on behalf of Helios.
CREATE TABLE public.agent (
    id                     BIGSERIAL PRIMARY KEY,
    name                   VARCHAR(255) NOT NULL UNIQUE,
    enrollment_token_hash  VARCHAR(255),
    token_hash             VARCHAR(255),
    enabled                BOOLEAN NOT NULL DEFAULT TRUE,
    last_seen_at           TIMESTAMPTZ
);

-- An environment is served by at most one agent (environment_id is unique).
CREATE TABLE public.agent_environment (
    agent_id        BIGINT NOT NULL REFERENCES public.agent (id) ON DELETE CASCADE,
    environment_id  BIGINT NOT NULL UNIQUE REFERENCES public.environment (id) ON DELETE CASCADE,
    PRIMARY KEY (agent_id, environment_id)
);

ALTER TABLE public.environment
    ADD COLUMN deployment_method VARCHAR(20) NOT NULL DEFAULT 'GITHUB';

ALTER TABLE public.helios_deployment
    ADD COLUMN agent_id BIGINT REFERENCES public.agent (id) ON DELETE SET NULL,
    ADD COLUMN cancel_requested BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE public.deployment_log_chunk (
    id             BIGSERIAL PRIMARY KEY,
    deployment_id  BIGINT NOT NULL REFERENCES public.helios_deployment (id) ON DELETE CASCADE,
    seq            INTEGER NOT NULL,
    text           TEXT NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_deployment_log_chunk_seq UNIQUE (deployment_id, seq)
);
