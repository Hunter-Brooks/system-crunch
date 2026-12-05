-- V4: M04 scheduler core (ADR 0004 approved schema).
-- Conventions as V2 and V3: world_id on every world-owned row; composite (world_id, id) foreign keys (I01).
-- Run history, checkpoints, snapshots, draws and AI outputs are append-only; approval rows may be decided once.

-- World seed (ADR 0004 Q1): set at creation, never changed, backfilled for existing rows.
ALTER TABLE worlds ADD COLUMN world_seed bigint;
UPDATE worlds SET world_seed = (random() * 9000000000000000000)::bigint WHERE world_seed IS NULL;
ALTER TABLE worlds
    ALTER COLUMN world_seed SET DEFAULT (random() * 9000000000000000000)::bigint,
    ALTER COLUMN world_seed SET NOT NULL;

CREATE FUNCTION reject_world_seed_change() RETURNS trigger AS $$
BEGIN
    IF NEW.world_seed IS DISTINCT FROM OLD.world_seed THEN
        RAISE EXCEPTION 'world seed is immutable';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER worlds_seed_immutable BEFORE UPDATE OF world_seed ON worlds
    FOR EACH ROW EXECUTE FUNCTION reject_world_seed_change();

-- Runs (ADR 0004 schema). Non-terminal runs are CREATED, RUNNING, PAUSED, APPROVAL_REQUIRED and INTERRUPTED.
CREATE TABLE scheduler_runs (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL REFERENCES worlds (id),
    status text NOT NULL CHECK (status IN (
        'CREATED', 'RUNNING', 'PAUSED', 'APPROVAL_REQUIRED', 'INTERRUPTED', 'FAILED', 'COMPLETED', 'CANCELLED')),
    target_minute bigint NOT NULL CHECK (target_minute >= 0),
    base_world_revision bigint NOT NULL CHECK (base_world_revision >= 0),
    last_sequence bigint NOT NULL DEFAULT 0 CHECK (last_sequence >= 0),
    jobs_processed integer NOT NULL DEFAULT 0 CHECK (jobs_processed BETWEEN 0 AND 10000),
    ai_calls integer NOT NULL DEFAULT 0 CHECK (ai_calls BETWEEN 0 AND 100),
    diagnostics jsonb NOT NULL DEFAULT '{}'::jsonb,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT scheduler_runs_world_id_key UNIQUE (world_id, id)
);
-- At most one non-terminal run per world (ADR 0004 schema).
CREATE UNIQUE INDEX scheduler_runs_one_open_per_world ON scheduler_runs (world_id)
    WHERE status NOT IN ('COMPLETED', 'FAILED', 'CANCELLED');

-- Pre-run snapshot, written once before the run starts (ADR 0004 Q2: full state plus hash).
CREATE TABLE run_snapshots (
    run_id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    world_revision bigint NOT NULL CHECK (world_revision >= 0),
    world_minute bigint NOT NULL CHECK (world_minute >= 0),
    state jsonb NOT NULL,
    state_hash text NOT NULL CHECK (char_length(state_hash) = 64),
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT run_snapshots_run_fk FOREIGN KEY (world_id, run_id) REFERENCES scheduler_runs (world_id, id)
);

-- Persistent queue. Priorities: 10 expiry, 20 travel, 30 information, 40 economy, 50 reactions, 60 factions,
-- 70 plans, 80 routine, 90 narrative (docs/simulation/engine.md). Attempts include the first try plus two retries.
CREATE TABLE queue_jobs (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL REFERENCES worlds (id),
    run_id uuid,
    due_minute bigint NOT NULL CHECK (due_minute >= 0),
    priority integer NOT NULL CHECK (priority IN (10, 20, 30, 40, 50, 60, 70, 80, 90)),
    insertion_seq bigserial NOT NULL,
    status text NOT NULL CHECK (status IN ('PENDING', 'CLAIMED', 'DONE', 'REJECTED', 'REVISED', 'FAILED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    payload jsonb NOT NULL,
    idempotency_key text NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 128),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT queue_jobs_world_id_key UNIQUE (world_id, id),
    CONSTRAINT queue_jobs_world_idempotency_key UNIQUE (world_id, idempotency_key),
    CONSTRAINT queue_jobs_run_fk FOREIGN KEY (world_id, run_id) REFERENCES scheduler_runs (world_id, id)
);
CREATE INDEX queue_jobs_order_idx ON queue_jobs (world_id, status, due_minute, priority, insertion_seq);

-- Checkpoints, written in the same transaction as the events and job status they cover.
CREATE TABLE run_checkpoints (
    run_id uuid NOT NULL,
    world_id uuid NOT NULL,
    seq bigint NOT NULL CHECK (seq >= 1),
    world_revision bigint NOT NULL CHECK (world_revision >= 0),
    world_minute bigint NOT NULL CHECK (world_minute >= 0),
    last_job_id uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run_id, seq),
    CONSTRAINT run_checkpoints_run_fk FOREIGN KEY (world_id, run_id) REFERENCES scheduler_runs (world_id, id),
    CONSTRAINT run_checkpoints_job_fk FOREIGN KEY (world_id, last_job_id) REFERENCES queue_jobs (world_id, id)
);

-- Approvals for major effects (ADR 0003 decision 3). A row is created pending (decision NULL) and may be decided once.
CREATE TABLE run_approvals (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    run_id uuid NOT NULL,
    job_id uuid NOT NULL,
    proposal jsonb NOT NULL,
    proposal_revision bigint NOT NULL CHECK (proposal_revision >= 0),
    decision text CHECK (decision IN ('approve', 'reject', 'revise')),
    actor text CHECK (actor IS NULL OR char_length(actor) BETWEEN 1 AND 64),
    decided_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT run_approvals_run_fk FOREIGN KEY (world_id, run_id) REFERENCES scheduler_runs (world_id, id),
    CONSTRAINT run_approvals_job_fk FOREIGN KEY (world_id, job_id) REFERENCES queue_jobs (world_id, id),
    CONSTRAINT run_approvals_decision_shape CHECK (
        (decision IS NULL AND actor IS NULL AND decided_at IS NULL)
        OR (decision IS NOT NULL AND actor IS NOT NULL AND decided_at IS NOT NULL))
);
CREATE UNIQUE INDEX run_approvals_one_pending_per_run ON run_approvals (run_id) WHERE decision IS NULL;
-- Each approval is decided once. Several major effects may be approved in one run (ADR 0004 amendment 2026-12-03);
-- only one approval may be pending at a time (run_approvals_one_pending_per_run).

-- Seeded resolution (ADR 0004 decision 2). Impossible and guaranteed outcomes bypass the roll.
CREATE TABLE seeded_draws (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    run_id uuid NOT NULL,
    job_id uuid NOT NULL,
    action_id text NOT NULL CHECK (char_length(action_id) BETWEEN 1 AND 64),
    draw_index integer NOT NULL CHECK (draw_index >= 0),
    algorithm_version integer NOT NULL CHECK (algorithm_version >= 1),
    seed_inputs jsonb NOT NULL,
    probability integer,
    draw integer,
    outcome text NOT NULL CHECK (outcome IN ('success', 'failure', 'impossible', 'guaranteed')),
    CONSTRAINT seeded_draws_run_action_index_key UNIQUE (run_id, action_id, draw_index),
    CONSTRAINT seeded_draws_run_fk FOREIGN KEY (world_id, run_id) REFERENCES scheduler_runs (world_id, id),
    CONSTRAINT seeded_draws_job_fk FOREIGN KEY (world_id, job_id) REFERENCES queue_jobs (world_id, id),
    CONSTRAINT seeded_draws_roll_shape CHECK (
        (outcome IN ('impossible', 'guaranteed') AND probability IS NULL AND draw IS NULL)
        OR (outcome IN ('success', 'failure')
            AND probability BETWEEN 5 AND 95
            AND draw BETWEEN 0 AND 99
            AND ((outcome = 'success') = (draw < probability))))
);

-- Recorded AI outputs. Exact replay reads these rows instead of calling the provider again (AC05, AC06).
CREATE TABLE ai_outputs (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    run_id uuid NOT NULL,
    job_id uuid NOT NULL,
    provider text NOT NULL CHECK (provider = 'mock'),
    request_hash text NOT NULL CHECK (char_length(request_hash) = 64),
    response jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ai_outputs_run_request_key UNIQUE (run_id, request_hash),
    CONSTRAINT ai_outputs_run_fk FOREIGN KEY (world_id, run_id) REFERENCES scheduler_runs (world_id, id),
    CONSTRAINT ai_outputs_job_fk FOREIGN KEY (world_id, job_id) REFERENCES queue_jobs (world_id, id)
);

-- Append-only history (I09): snapshots, checkpoints, draws and AI outputs cannot be changed or removed.
CREATE FUNCTION reject_scheduler_history_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'scheduler history is immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER run_snapshots_immutable BEFORE UPDATE OR DELETE ON run_snapshots
    FOR EACH ROW EXECUTE FUNCTION reject_scheduler_history_mutation();
CREATE TRIGGER run_checkpoints_immutable BEFORE UPDATE OR DELETE ON run_checkpoints
    FOR EACH ROW EXECUTE FUNCTION reject_scheduler_history_mutation();
CREATE TRIGGER seeded_draws_immutable BEFORE UPDATE OR DELETE ON seeded_draws
    FOR EACH ROW EXECUTE FUNCTION reject_scheduler_history_mutation();
CREATE TRIGGER ai_outputs_immutable BEFORE UPDATE OR DELETE ON ai_outputs
    FOR EACH ROW EXECUTE FUNCTION reject_scheduler_history_mutation();

-- Approvals: a row can be decided once. Its proposal and identity never change, and it cannot be deleted.
CREATE FUNCTION guard_run_approval_change() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'approval history is immutable';
    END IF;
    IF OLD.decision IS NOT NULL THEN
        RAISE EXCEPTION 'approval decision is final';
    END IF;
    IF NEW.id <> OLD.id OR NEW.run_id <> OLD.run_id OR NEW.job_id <> OLD.job_id
        OR NEW.proposal IS DISTINCT FROM OLD.proposal
        OR NEW.proposal_revision <> OLD.proposal_revision THEN
        RAISE EXCEPTION 'approval proposal is immutable';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER run_approvals_guard BEFORE UPDATE OR DELETE ON run_approvals
    FOR EACH ROW EXECUTE FUNCTION guard_run_approval_change();
