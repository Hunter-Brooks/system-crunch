# ADR 0003: M03 events decisions

Status: Approved by developer (2026-12-03) as recommended in the M03 gate. M02 closed by developer (2026-12-03, ADR 0002).
Requirements: R04 R06 R13. Acceptance: AC04 (partial, see decision 1), AC13.

## Decisions

1. Scope: M03 covers immutable events and effects, the causal DAG with cycle rejection, revision checks and the timeline. The run lifecycle, persistent queue, checkpoints and approval pause are M04 (Scheduler). AC04 (major war: pause before effects, approve exactly once, reject with no effects) is therefore not fully tested in M03. Traceability records AC04 as partial in M03 and complete in M04. The developer approved this split (2026-12-03).
2. Draft limits adopted as drafted in docs/simulation/engine.md: 10000 jobs/run, 100 AI calls, causal depth 32, 500 jobs/timestamp, 2 retries, 3 revisions, 365 days/run. Calendar: the engine doc draft (24h days, 365d years) was recorded here as adopted, but V2 world_settings uses 30 days/month and 12 months/year (360-day year). This was not checked before recording. Resolved in decision 4 below. Limits are enforced in code and tests where the owning behaviour exists in M03; the rest is enforced in M04. Changes require a new ADR.
3. Major-effect defaults for AC04 (applied in M04 when the approval gate exists): new major NPC/faction, major NPC death, significant destruction, war, territory transfer, major magical catastrophe, major political action against PCs. Minor routine travel, rumours, ordinary transactions and relationship changes are recorded automatically. Developer confirmed the list (2026-12-03).
4. Calendar (developer approved 2026-12-03): a V3 migration replaces world_settings days_per_month and months_per_year with days_per_year = 365 (no data exists yet). Minutes per day stays 1440. Year length is 365 days.
5. Event significance is an integer 0 to 100. Visibility is an enum: public, restricted, secret (developer approved 2026-12-03; agents.md requires numeric scales to be reviewed before coding). Known gap (developer decision 2026-12-03): M03 stores and returns visibility but applies no filter, because no player or DM identity or role model exists yet. Visibility enforcement for restricted and secret events is deferred to M08 Governance (R06), which owns roles. Until M08, timeline, detail and causality endpoints return events of every visibility to any caller. This gap must not be shipped to users before M08.
6. Closed M03 effect catalog: entity_renamed and entity_archived. Both act on M02 registry rows with expected revision checks. Any other effect type is rejected with no writes (I16).
7. Schema and API (developer approved 2026-12-03): world_events (immutable, world-scoped sequence, idempotency key per world), event_participants (roles actor, target, witness), event_causes (each cause has a lower sequence than its effect; depth <= 32), event_effects (immutable, typed, revision before and after). Endpoints under /api/v1 replace the draft /worlds/{id}/events and /events/{id}/causality paths. No PATCH or DELETE on events; corrections are deferred to M13.
8. Writes are one transaction: lock the world row, check expectedWorldRevision and target revisions, insert event rows, apply effects, increment worlds.revision (I15). Testcontainers tests must cover each rejection path and show that no rows were written.

9. M03 milestone review approved by developer (2026-12-03), recorded without commit or push. Traceability: AC13 covered; AC04 partial until M04.

## Consequences
- M03 schema, API and rule details are finalized with the developer before implementation (M03.md task 1). This ADR does not yet fix table columns.
- Visibility filtering is an open item for M08 (see decision 5).
- No commits or pushes are authorized by this ADR.
