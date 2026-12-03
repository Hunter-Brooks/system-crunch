-- V2: M02 world management core schema (ADR 0002 decision 3).
-- Conventions:
--   UUID primary keys; world_id on every world-owned row.
--   Composite (world_id, id) foreign keys enforce same-world references (I01).
--   Archive rather than delete (I17): entities carry an archived flag; no DELETE path exists.
--   Mutable records carry revision for optimistic concurrency.
--   Subtype tables (locations, territories, routes, map_assets, population_groups, factions, characters) share the id of
--   their entities row; the composite (world_id, id, kind) foreign key ties each subtype to its registry kind.
-- Deferred to later milestones: relationships, beliefs, memories, events, economy, magic, narrative and AI tables.

CREATE TABLE worlds (
    id uuid PRIMARY KEY,
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120),
    world_minute bigint NOT NULL DEFAULT 0 CHECK (world_minute >= 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE world_settings (
    world_id uuid PRIMARY KEY REFERENCES worlds (id),
    epoch_offset_minutes bigint NOT NULL DEFAULT 0,
    minutes_per_day integer NOT NULL DEFAULT 1440 CHECK (minutes_per_day > 0),
    days_per_month integer NOT NULL DEFAULT 30 CHECK (days_per_month > 0),
    months_per_year integer NOT NULL DEFAULT 12 CHECK (months_per_year > 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0)
);

CREATE TABLE entities (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL REFERENCES worlds (id),
    kind text NOT NULL CHECK (kind IN ('character', 'location', 'territory', 'route', 'map_asset', 'faction', 'population_group')),
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 200),
    archived boolean NOT NULL DEFAULT false,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT entities_world_id_key UNIQUE (world_id, id),
    CONSTRAINT entities_world_kind_key UNIQUE (world_id, id, kind)
);
CREATE INDEX entities_world_kind_idx ON entities (world_id, kind);
CREATE INDEX entities_world_name_idx ON entities (world_id, name);

CREATE TABLE entity_aliases (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    entity_id uuid NOT NULL,
    alias text NOT NULL CHECK (char_length(alias) BETWEEN 1 AND 200),
    CONSTRAINT entity_aliases_entity_fk FOREIGN KEY (world_id, entity_id) REFERENCES entities (world_id, id),
    CONSTRAINT entity_aliases_unique UNIQUE (world_id, entity_id, alias)
);
CREATE INDEX entity_aliases_world_alias_idx ON entity_aliases (world_id, alias);

CREATE TABLE entity_tags (
    world_id uuid NOT NULL,
    entity_id uuid NOT NULL,
    tag text NOT NULL CHECK (char_length(tag) BETWEEN 1 AND 64),
    PRIMARY KEY (world_id, entity_id, tag),
    CONSTRAINT entity_tags_entity_fk FOREIGN KEY (world_id, entity_id) REFERENCES entities (world_id, id)
);

CREATE TABLE locations (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    kind text NOT NULL DEFAULT 'location' CHECK (kind = 'location'),
    parent_id uuid,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    CONSTRAINT locations_world_id_key UNIQUE (world_id, id),
    CONSTRAINT locations_entity_fk FOREIGN KEY (world_id, id, kind) REFERENCES entities (world_id, id, kind),
    CONSTRAINT locations_parent_fk FOREIGN KEY (world_id, parent_id) REFERENCES locations (world_id, id),
    CONSTRAINT locations_no_self_parent CHECK (parent_id IS NULL OR parent_id <> id)
);
CREATE INDEX locations_world_parent_idx ON locations (world_id, parent_id);

CREATE TABLE territories (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    kind text NOT NULL DEFAULT 'territory' CHECK (kind = 'territory'),
    boundary geometry(Polygon, 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    CONSTRAINT territories_world_id_key UNIQUE (world_id, id),
    CONSTRAINT territories_entity_fk FOREIGN KEY (world_id, id, kind) REFERENCES entities (world_id, id, kind),
    CONSTRAINT territories_boundary_valid CHECK (boundary IS NULL OR ST_IsValid(boundary))
);
CREATE INDEX territories_boundary_gist_idx ON territories USING gist (boundary);

CREATE TABLE territory_claims (
    world_id uuid NOT NULL,
    territory_id uuid NOT NULL,
    claimant_id uuid NOT NULL,
    claimant_kind text NOT NULL CHECK (claimant_kind IN ('faction', 'population_group')),
    since_minute bigint,
    PRIMARY KEY (world_id, territory_id, claimant_id),
    CONSTRAINT territory_claims_territory_fk FOREIGN KEY (world_id, territory_id) REFERENCES territories (world_id, id),
    CONSTRAINT territory_claims_claimant_fk FOREIGN KEY (world_id, claimant_id, claimant_kind) REFERENCES entities (world_id, id, kind)
);
CREATE INDEX territory_claims_world_claimant_idx ON territory_claims (world_id, claimant_id);

CREATE TABLE routes (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    kind text NOT NULL DEFAULT 'route' CHECK (kind = 'route'),
    origin_id uuid NOT NULL,
    destination_id uuid NOT NULL,
    duration_minutes integer NOT NULL CHECK (duration_minutes > 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    CONSTRAINT routes_world_id_key UNIQUE (world_id, id),
    CONSTRAINT routes_entity_fk FOREIGN KEY (world_id, id, kind) REFERENCES entities (world_id, id, kind),
    CONSTRAINT routes_origin_fk FOREIGN KEY (world_id, origin_id) REFERENCES locations (world_id, id),
    CONSTRAINT routes_destination_fk FOREIGN KEY (world_id, destination_id) REFERENCES locations (world_id, id),
    CONSTRAINT routes_endpoints_differ CHECK (origin_id <> destination_id)
);
CREATE INDEX routes_world_origin_idx ON routes (world_id, origin_id);
CREATE INDEX routes_world_destination_idx ON routes (world_id, destination_id);

CREATE TABLE map_assets (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    kind text NOT NULL DEFAULT 'map_asset' CHECK (kind = 'map_asset'),
    asset_ref text NOT NULL CHECK (char_length(asset_ref) BETWEEN 1 AND 500),
    planar_scale_units_per_pixel numeric(12, 4) CHECK (planar_scale_units_per_pixel IS NULL OR planar_scale_units_per_pixel > 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    CONSTRAINT map_assets_world_id_key UNIQUE (world_id, id),
    CONSTRAINT map_assets_entity_fk FOREIGN KEY (world_id, id, kind) REFERENCES entities (world_id, id, kind)
);

CREATE TABLE population_groups (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    kind text NOT NULL DEFAULT 'population_group' CHECK (kind = 'population_group'),
    member_count integer NOT NULL CHECK (member_count >= 0),
    culture_name text CHECK (culture_name IS NULL OR char_length(culture_name) BETWEEN 1 AND 120),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    CONSTRAINT population_groups_world_id_key UNIQUE (world_id, id),
    CONSTRAINT population_groups_entity_fk FOREIGN KEY (world_id, id, kind) REFERENCES entities (world_id, id, kind)
);

CREATE TABLE characters (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    kind text NOT NULL DEFAULT 'character' CHECK (kind = 'character'),
    role_type text NOT NULL CHECK (role_type IN ('npc', 'pc')),
    CONSTRAINT characters_world_id_key UNIQUE (world_id, id),
    CONSTRAINT characters_world_role_key UNIQUE (world_id, id, role_type),
    CONSTRAINT characters_entity_fk FOREIGN KEY (world_id, id, kind) REFERENCES entities (world_id, id, kind)
);
CREATE INDEX characters_world_role_idx ON characters (world_id, role_type);

-- NPC tier data. role_type is pinned to 'npc' so a PC can never carry NPC data (I04 at schema level).
CREATE TABLE npc_profiles (
    character_id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    role_type text NOT NULL DEFAULT 'npc' CHECK (role_type = 'npc'),
    tier text NOT NULL CHECK (tier IN ('major', 'minor')),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    CONSTRAINT npc_profiles_character_fk FOREIGN KEY (world_id, character_id, role_type) REFERENCES characters (world_id, id, role_type)
);
CREATE INDEX npc_profiles_world_tier_idx ON npc_profiles (world_id, tier);

-- PC data. Deliberately has no autonomy, goal or plan fields (I04: no autonomous PC actions; R06: PCs never independently controlled).
CREATE TABLE player_profiles (
    character_id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    role_type text NOT NULL DEFAULT 'pc' CHECK (role_type = 'pc'),
    CONSTRAINT player_profiles_character_fk FOREIGN KEY (world_id, character_id, role_type) REFERENCES characters (world_id, id, role_type)
);

CREATE TABLE factions (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    kind text NOT NULL DEFAULT 'faction' CHECK (kind = 'faction'),
    summary text CHECK (summary IS NULL OR char_length(summary) <= 2000),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    CONSTRAINT factions_world_id_key UNIQUE (world_id, id),
    CONSTRAINT factions_entity_fk FOREIGN KEY (world_id, id, kind) REFERENCES entities (world_id, id, kind)
);

CREATE TABLE faction_roles (
    id uuid PRIMARY KEY,
    world_id uuid NOT NULL,
    faction_id uuid NOT NULL,
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120),
    authority_level integer NOT NULL DEFAULT 0 CHECK (authority_level >= 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    CONSTRAINT faction_roles_faction_fk FOREIGN KEY (world_id, faction_id) REFERENCES factions (world_id, id),
    CONSTRAINT faction_roles_name_key UNIQUE (world_id, faction_id, name),
    CONSTRAINT faction_roles_faction_role_key UNIQUE (world_id, faction_id, id)
);

CREATE TABLE faction_memberships (
    world_id uuid NOT NULL,
    faction_id uuid NOT NULL,
    character_id uuid NOT NULL,
    role_id uuid,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    PRIMARY KEY (world_id, faction_id, character_id),
    CONSTRAINT faction_memberships_faction_fk FOREIGN KEY (world_id, faction_id) REFERENCES factions (world_id, id),
    CONSTRAINT faction_memberships_character_fk FOREIGN KEY (world_id, character_id) REFERENCES characters (world_id, id),
    CONSTRAINT faction_memberships_role_fk FOREIGN KEY (world_id, faction_id, role_id) REFERENCES faction_roles (world_id, faction_id, id)
);
CREATE INDEX faction_memberships_world_character_idx ON faction_memberships (world_id, character_id);
