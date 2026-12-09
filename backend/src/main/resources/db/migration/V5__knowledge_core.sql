-- V5: M05 knowledge core (ADR 0005, including delegated decisions 11-17).
-- Conventions as V2-V4: world_id on every world-owned row; composite (world_id, id) foreign keys (I01).
-- Canonical facts, belief evidence, memory lineage and relationship history are append-only (I09, I16, I17).
-- Entity kind (character) is checked by the service: a composite foreign key cannot filter on kind.

-- Canonical facts (I16). Immutable in M05; corrections are deferred to M13.
CREATE TABLE world_facts (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL REFERENCES worlds (id),
    proposition text NOT NULL CHECK (char_length(proposition) BETWEEN 1 AND 2000),
    subject_entity_id uuid,
    truth boolean NOT NULL,
    confidentiality text NOT NULL CHECK (confidentiality IN ('public', 'restricted', 'secret')),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT world_facts_world_id_key UNIQUE (world_id, id),
    CONSTRAINT world_facts_subject_fk FOREIGN KEY (world_id, subject_entity_id) REFERENCES entities (world_id, id)
);

-- Transmissions move information from a source to a recipient (ADR 0005 decisions 4, 5, 14).
-- claimed_truth is set exactly when a canonical fact is linked.
CREATE TABLE information_transmissions (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL REFERENCES worlds (id),
    source_entity_id uuid NOT NULL,
    recipient_entity_id uuid NOT NULL,
    channel text NOT NULL CHECK (channel IN ('word_of_mouth', 'messenger', 'letter')),
    proposition text NOT NULL CHECK (char_length(proposition) BETWEEN 1 AND 2000),
    fact_id uuid,
    claimed_truth boolean,
    reliability integer NOT NULL CHECK (reliability BETWEEN 0 AND 100),
    salience integer NOT NULL CHECK (salience BETWEEN 0 AND 100),
    confidentiality text NOT NULL CHECK (confidentiality IN ('public', 'restricted', 'secret')),
    departure_minute bigint NOT NULL CHECK (departure_minute >= 0),
    delivery_minute bigint NOT NULL,
    status text NOT NULL CHECK (status IN ('scheduled', 'delivered')),
    delivered_minute bigint,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT information_transmissions_world_id_key UNIQUE (world_id, id),
    CONSTRAINT information_transmissions_source_fk FOREIGN KEY (world_id, source_entity_id) REFERENCES entities (world_id, id),
    CONSTRAINT information_transmissions_recipient_fk FOREIGN KEY (world_id, recipient_entity_id) REFERENCES entities (world_id, id),
    CONSTRAINT information_transmissions_fact_fk FOREIGN KEY (world_id, fact_id) REFERENCES world_facts (world_id, id),
    CONSTRAINT information_transmissions_no_self CHECK (source_entity_id <> recipient_entity_id),
    CONSTRAINT information_transmissions_delivery_order CHECK (delivery_minute >= departure_minute),
    CONSTRAINT information_transmissions_fact_shape CHECK ((fact_id IS NULL) = (claimed_truth IS NULL)),
    CONSTRAINT information_transmissions_delivered_shape CHECK ((status = 'delivered') = (delivered_minute IS NOT NULL))
);
CREATE INDEX information_transmissions_due_idx ON information_transmissions (world_id, status, delivery_minute, id);

-- Beliefs are subjective (I07). One belief per holder and proposition key; the first delivering transmission is its source.
-- is_true is set exactly when a fact is linked (true or false rumour); unlinked rumours have unknown truth.
CREATE TABLE beliefs (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL REFERENCES worlds (id),
    holder_entity_id uuid NOT NULL,
    proposition text NOT NULL CHECK (char_length(proposition) BETWEEN 1 AND 2000),
    proposition_key text NOT NULL CHECK (char_length(proposition_key) BETWEEN 1 AND 2100),
    fact_id uuid,
    is_true boolean,
    confidence integer NOT NULL CHECK (confidence BETWEEN 0 AND 100),
    acquired_minute bigint NOT NULL CHECK (acquired_minute >= 0),
    source_transmission_id uuid NOT NULL,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT beliefs_world_id_key UNIQUE (world_id, id),
    CONSTRAINT beliefs_holder_key_unique UNIQUE (world_id, holder_entity_id, proposition_key),
    CONSTRAINT beliefs_holder_fk FOREIGN KEY (world_id, holder_entity_id) REFERENCES entities (world_id, id),
    CONSTRAINT beliefs_fact_fk FOREIGN KEY (world_id, fact_id) REFERENCES world_facts (world_id, id),
    CONSTRAINT beliefs_source_fk FOREIGN KEY (world_id, source_transmission_id) REFERENCES information_transmissions (world_id, id),
    CONSTRAINT beliefs_truth_shape CHECK ((fact_id IS NULL) = (is_true IS NULL))
);
CREATE INDEX beliefs_holder_idx ON beliefs (world_id, holder_entity_id, acquired_minute, id);

-- Every delivery that touches a belief is recorded here (append-only).
CREATE TABLE belief_evidence (
    world_id uuid NOT NULL,
    belief_id uuid NOT NULL,
    transmission_id uuid NOT NULL,
    weight integer NOT NULL CHECK (weight BETWEEN 0 AND 100),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (belief_id, transmission_id),
    CONSTRAINT belief_evidence_belief_fk FOREIGN KEY (world_id, belief_id) REFERENCES beliefs (world_id, id),
    CONSTRAINT belief_evidence_transmission_fk FOREIGN KEY (world_id, transmission_id) REFERENCES information_transmissions (world_id, id)
);

-- Memories (ADR 0005 decision 7). Rows are never deleted (I17). Summaries have no source belief.
CREATE TABLE memories (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL REFERENCES worlds (id),
    holder_entity_id uuid NOT NULL,
    summary text NOT NULL CHECK (char_length(summary) BETWEEN 1 AND 2000),
    salience integer NOT NULL CHECK (salience BETWEEN 0 AND 100),
    status text NOT NULL CHECK (status IN ('active', 'consolidated', 'decayed')),
    visibility text NOT NULL CHECK (visibility IN ('public', 'restricted', 'secret')),
    source_belief_id uuid,
    at_minute bigint NOT NULL CHECK (at_minute >= 0),
    last_decay_day bigint NOT NULL CHECK (last_decay_day >= 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT memories_world_id_key UNIQUE (world_id, id),
    CONSTRAINT memories_holder_fk FOREIGN KEY (world_id, holder_entity_id) REFERENCES entities (world_id, id),
    CONSTRAINT memories_belief_fk FOREIGN KEY (world_id, source_belief_id) REFERENCES beliefs (world_id, id)
);
CREATE INDEX memories_holder_idx ON memories (world_id, holder_entity_id, at_minute, id);
CREATE INDEX memories_maintenance_idx ON memories (world_id, status, salience);

-- Summary lineage: a consolidated summary links to each source memory (append-only).
CREATE TABLE memory_lineage (
    world_id uuid NOT NULL,
    summary_memory_id uuid NOT NULL,
    source_memory_id uuid NOT NULL,
    PRIMARY KEY (summary_memory_id, source_memory_id),
    CONSTRAINT memory_lineage_summary_fk FOREIGN KEY (world_id, summary_memory_id) REFERENCES memories (world_id, id),
    CONSTRAINT memory_lineage_source_fk FOREIGN KEY (world_id, source_memory_id) REFERENCES memories (world_id, id),
    CONSTRAINT memory_lineage_no_self CHECK (summary_memory_id <> source_memory_id)
);

-- Directional relationships (ADR 0005 decision 8): six dimensions, each -100 to 100.
CREATE TABLE relationships (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL REFERENCES worlds (id),
    source_entity_id uuid NOT NULL,
    target_entity_id uuid NOT NULL,
    trust smallint NOT NULL CHECK (trust BETWEEN -100 AND 100),
    affection smallint NOT NULL CHECK (affection BETWEEN -100 AND 100),
    fear smallint NOT NULL CHECK (fear BETWEEN -100 AND 100),
    loyalty smallint NOT NULL CHECK (loyalty BETWEEN -100 AND 100),
    resentment smallint NOT NULL CHECK (resentment BETWEEN -100 AND 100),
    respect smallint NOT NULL CHECK (respect BETWEEN -100 AND 100),
    revision bigint NOT NULL CHECK (revision >= 1),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT relationships_world_id_key UNIQUE (world_id, id),
    CONSTRAINT relationships_pair_key UNIQUE (world_id, source_entity_id, target_entity_id),
    CONSTRAINT relationships_source_fk FOREIGN KEY (world_id, source_entity_id) REFERENCES entities (world_id, id),
    CONSTRAINT relationships_target_fk FOREIGN KEY (world_id, target_entity_id) REFERENCES entities (world_id, id),
    CONSTRAINT relationships_no_self CHECK (source_entity_id <> target_entity_id)
);

-- Relationship history: one row per revision, appended on every change (append-only).
CREATE TABLE relationship_history (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    relationship_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision >= 1),
    trust smallint NOT NULL CHECK (trust BETWEEN -100 AND 100),
    affection smallint NOT NULL CHECK (affection BETWEEN -100 AND 100),
    fear smallint NOT NULL CHECK (fear BETWEEN -100 AND 100),
    loyalty smallint NOT NULL CHECK (loyalty BETWEEN -100 AND 100),
    resentment smallint NOT NULL CHECK (resentment BETWEEN -100 AND 100),
    respect smallint NOT NULL CHECK (respect BETWEEN -100 AND 100),
    changed_minute bigint NOT NULL CHECK (changed_minute >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT relationship_history_revision_key UNIQUE (relationship_id, revision),
    CONSTRAINT relationship_history_fk FOREIGN KEY (world_id, relationship_id) REFERENCES relationships (world_id, id)
);

-- Immutability (I09, I16, I17): these rows cannot be changed or removed.
CREATE FUNCTION reject_knowledge_history_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'knowledge history is immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER world_facts_immutable BEFORE UPDATE OR DELETE ON world_facts
    FOR EACH ROW EXECUTE FUNCTION reject_knowledge_history_mutation();
CREATE TRIGGER belief_evidence_immutable BEFORE UPDATE OR DELETE ON belief_evidence
    FOR EACH ROW EXECUTE FUNCTION reject_knowledge_history_mutation();
CREATE TRIGGER memory_lineage_immutable BEFORE UPDATE OR DELETE ON memory_lineage
    FOR EACH ROW EXECUTE FUNCTION reject_knowledge_history_mutation();
CREATE TRIGGER relationship_history_immutable BEFORE UPDATE OR DELETE ON relationship_history
    FOR EACH ROW EXECUTE FUNCTION reject_knowledge_history_mutation();
