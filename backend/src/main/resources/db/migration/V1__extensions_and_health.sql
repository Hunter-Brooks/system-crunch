-- V1: extensions and health table only (decision B08, docs/decisions/0001-m01-readiness-decisions.md).
-- Domain DDL starts in M02 after its persistence design gate.

CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE system_health (
    id smallint PRIMARY KEY CHECK (id = 1),
    schema_version text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO system_health (id, schema_version) VALUES (1, 'V1');
