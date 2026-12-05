-- V3: M03 calendar correction and immutable event ledger (ADR 0003 decisions 4-8).
-- Conventions as V2: world_id on every world-owned row; composite (world_id, ...) foreign keys (I01).
-- Event history is append-only (I09): UPDATE and DELETE on event tables are rejected by trigger.
-- Corrections are deferred to M13; no PATCH or DELETE path exists for events.

-- Calendar (ADR 0003 decision 4): 365-day years replace the V2 30 x 12 months.
ALTER TABLE world_settings
    DROP COLUMN days_per_month,
    DROP COLUMN months_per_year,
    ADD COLUMN days_per_year integer NOT NULL DEFAULT 365 CHECK (days_per_year > 0);

-- Events (ADR 0003 decision 7). Ledger sequence is unique per world and assigned under a world row lock.
CREATE TABLE world_events (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL REFERENCES worlds (id),
    sequence_no bigint NOT NULL CHECK (sequence_no >= 1),
    occurred_at_minute bigint NOT NULL CHECK (occurred_at_minute >= 0),
    kind text NOT NULL CHECK (char_length(kind) BETWEEN 1 AND 64),
    summary text NOT NULL CHECK (char_length(summary) BETWEEN 1 AND 2000),
    significance integer NOT NULL CHECK (significance BETWEEN 0 AND 100),
    visibility text NOT NULL CHECK (visibility IN ('public', 'restricted', 'secret')),
    causal_depth integer NOT NULL CHECK (causal_depth BETWEEN 0 AND 32),
    idempotency_key text NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 128),
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT world_events_world_id_key UNIQUE (world_id, id),
    CONSTRAINT world_events_world_id_seq_key UNIQUE (world_id, id, sequence_no),
    CONSTRAINT world_events_world_sequence_key UNIQUE (world_id, sequence_no),
    CONSTRAINT world_events_idempotency_key UNIQUE (world_id, idempotency_key)
);
CREATE INDEX world_events_world_occurred_idx ON world_events (world_id, occurred_at_minute);

-- Participants: an entity in the same world takes a role in an event.
CREATE TABLE event_participants (
    world_id uuid NOT NULL,
    event_id uuid NOT NULL,
    entity_id uuid NOT NULL,
    role text NOT NULL CHECK (role IN ('actor', 'target', 'witness')),
    PRIMARY KEY (world_id, event_id, entity_id, role),
    CONSTRAINT event_participants_event_fk FOREIGN KEY (world_id, event_id) REFERENCES world_events (world_id, id),
    CONSTRAINT event_participants_entity_fk FOREIGN KEY (world_id, entity_id) REFERENCES entities (world_id, id)
);
CREATE INDEX event_participants_world_entity_idx ON event_participants (world_id, entity_id);

-- Causal edges. Each cause has a strictly lower sequence than its effect, so the graph is acyclic by construction (I02).
CREATE TABLE event_causes (
    world_id uuid NOT NULL,
    event_id uuid NOT NULL,
    event_sequence_no bigint NOT NULL,
    cause_event_id uuid NOT NULL,
    cause_sequence_no bigint NOT NULL,
    PRIMARY KEY (world_id, event_id, cause_event_id),
    CONSTRAINT event_causes_event_fk FOREIGN KEY (world_id, event_id, event_sequence_no)
        REFERENCES world_events (world_id, id, sequence_no),
    CONSTRAINT event_causes_cause_fk FOREIGN KEY (world_id, cause_event_id, cause_sequence_no)
        REFERENCES world_events (world_id, id, sequence_no),
    CONSTRAINT event_causes_no_self CHECK (event_id <> cause_event_id),
    CONSTRAINT event_causes_earlier CHECK (cause_sequence_no < event_sequence_no)
);
CREATE INDEX event_causes_world_cause_idx ON event_causes (world_id, cause_event_id);

-- Effects: closed catalog (ADR 0003 decision 6). Each effect records the target revision before and after.
CREATE TABLE event_effects (
    world_id uuid NOT NULL,
    event_id uuid NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal >= 0),
    effect_type text NOT NULL CHECK (effect_type IN ('entity_renamed', 'entity_archived')),
    target_entity_id uuid NOT NULL,
    revision_before bigint NOT NULL CHECK (revision_before >= 0),
    revision_after bigint NOT NULL,
    new_name text,
    PRIMARY KEY (world_id, event_id, ordinal),
    CONSTRAINT event_effects_event_fk FOREIGN KEY (world_id, event_id) REFERENCES world_events (world_id, id),
    CONSTRAINT event_effects_target_fk FOREIGN KEY (world_id, target_entity_id) REFERENCES entities (world_id, id),
    CONSTRAINT event_effects_revision_step CHECK (revision_after = revision_before + 1),
    CONSTRAINT event_effects_payload CHECK (
        (effect_type = 'entity_renamed' AND new_name IS NOT NULL AND char_length(new_name) BETWEEN 1 AND 200)
        OR (effect_type = 'entity_archived' AND new_name IS NULL)
    )
);
CREATE INDEX event_effects_world_target_idx ON event_effects (world_id, target_entity_id);

-- Immutability (I09, I15): event history rows cannot be changed or removed.
CREATE FUNCTION reject_event_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'event history is immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER world_events_immutable BEFORE UPDATE OR DELETE ON world_events
    FOR EACH ROW EXECUTE FUNCTION reject_event_mutation();
CREATE TRIGGER event_participants_immutable BEFORE UPDATE OR DELETE ON event_participants
    FOR EACH ROW EXECUTE FUNCTION reject_event_mutation();
CREATE TRIGGER event_causes_immutable BEFORE UPDATE OR DELETE ON event_causes
    FOR EACH ROW EXECUTE FUNCTION reject_event_mutation();
CREATE TRIGGER event_effects_immutable BEFORE UPDATE OR DELETE ON event_effects
    FOR EACH ROW EXECUTE FUNCTION reject_event_mutation();
