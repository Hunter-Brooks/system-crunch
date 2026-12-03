# ADR 0002: M02 world management decisions

Status: Approved by developer (2026-12-03) as recommended in the M02 gate. Milestone M01 declared complete by developer (2026-12-03).
Requirements: R01 R02 R08. Acceptance: AC01 (in scope). AC03 moved to M07.

## Decisions

1. AC03 (malicious AI proposal rejected) moves from M02 to M07. M02 has no AI proposal pipeline. In M02 the underlying invariant (PC is never an agent; no autonomous PC fields in the schema) is enforced through schema constraints and direct service-rule tests. Traceability and M02.md are updated to match. M07 already lists AC03.
2. R02 approval: M02 supports manual DM-authored creation only. Major/minor tier is stored as data. Approval gating for major NPC generation is added in M08 (approval_requests, approval_decisions). No approval tables are created in M02.
3. M02 schema set (each table carries world_id, UUID primary key, revision and archived flag; composite world/id foreign keys per I01):
   worlds, world_settings (calendar fields only), entities, entity_aliases, entity_tags, locations, routes, territories, territory_claims, map_assets, characters, npc_profiles, player_profiles, population_groups, factions, faction_memberships, faction_roles.
   Deferred to later milestones: relationships, beliefs, memories, events, economy, magic, narrative and AI tables.
4. API: all new endpoints live under /api/v1 with typed request and response schemas. /actuator/health stays at the root (ADR 0001 decision 15).
5. Search: case-insensitive substring match (ILIKE) over entity names and aliases, with LIKE wildcards escaped so input matches literally. A btree index cannot serve an infix match, so this is a scan within the world; acceptable at M02 scale and to be revisited (for example pg_trgm) if AC20 measurements require it. No new PostgreSQL extension and no vector search in M02.
6. Persistence gate: explicit columns, nullability, constraints and indexes for the M02 set are finalized in the V2 migration before implementation. Remaining table groups are not implied complete.
7. UI tests: not applicable to M02 because M02 adds no user interface. No frontend tests are required for M02 (developer approved 2026-12-03). M02.md task 3 "UI tests as applicable" is satisfied by this decision.
8. Search result cap: search returns at most 100 entities, ordered by name then id (developer approved 2026-12-03). Revisit with AC20 measurements if needed.

## Consequences
- AC01 is tested through the composite world/id foreign keys and service checks.
- Traceability (docs/testing/traceability.md) and docs/implementation/M02.md are updated to match decision 1.
- Nothing in this ADR authorizes commits or pushes.
