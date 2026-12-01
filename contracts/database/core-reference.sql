-- Draft reference, not executable migration set.
CREATE TABLE worlds (id uuid PRIMARY KEY, name text NOT NULL, world_minute bigint NOT NULL DEFAULT 0, revision bigint NOT NULL DEFAULT 0, seed bigint NOT NULL);
CREATE TABLE entities (id uuid PRIMARY KEY, world_id uuid NOT NULL REFERENCES worlds(id), kind text NOT NULL, name text NOT NULL, archived boolean NOT NULL DEFAULT false, revision bigint NOT NULL DEFAULT 0, UNIQUE(world_id,id));
CREATE TABLE world_events (id uuid PRIMARY KEY, world_id uuid NOT NULL REFERENCES worlds(id), occurred_at bigint NOT NULL, kind text NOT NULL, description text NOT NULL, UNIQUE(world_id,id));
CREATE TABLE event_causes (world_id uuid NOT NULL, event_id uuid NOT NULL, cause_id uuid NOT NULL, PRIMARY KEY(world_id,event_id,cause_id), FOREIGN KEY(world_id,event_id) REFERENCES world_events(world_id,id), FOREIGN KEY(world_id,cause_id) REFERENCES world_events(world_id,id), CHECK(event_id<>cause_id));
CREATE TABLE scheduled_jobs (id uuid PRIMARY KEY, world_id uuid NOT NULL REFERENCES worlds(id), due_at bigint NOT NULL, priority integer NOT NULL, sequence bigint NOT NULL, kind text NOT NULL, payload jsonb NOT NULL, status text NOT NULL, idempotency_key text NOT NULL, UNIQUE(world_id,idempotency_key), UNIQUE(world_id,sequence));
CREATE INDEX jobs_due ON scheduled_jobs(world_id,status,due_at,priority,sequence);
-- Add revision lineage, immutable event enforcement, cycle checks, run ownership and full domain tables before production.
