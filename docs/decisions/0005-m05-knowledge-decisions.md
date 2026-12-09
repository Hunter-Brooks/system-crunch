# ADR 0005: M05 knowledge decisions

Status: Closed 2026-12-09 under the developer's delegation ("best judgement for all then close"). Gate questions Q1 to Q5 resolved by the agent (decisions 11 to 17). Closure decisions 18 to 22. Not committed or pushed. M04 closed by developer (2026-12-05, ADR 0004 decision 9).
Requirements: R03 (directional relationships only, see decision 1), R05. Acceptance: AC02, AC23 (docs/testing/acceptance.md).

No M05 migration or endpoint code may be written until the developer approves this ADR or a revised version.

## Context

Read: docs/simulation/agents.md, docs/domain/model.md (invariants I01, I07, I09, I15, I16, I17), docs/domain/persistence.md (table groups), docs/ai/design.md (NPC context must never leak hidden truth).

Existing tables M05 references: entities, characters, npc_profiles, factions, population_groups, world_events. The latest migration is V4 (scheduler core).

## Decisions (proposed)

1. Scope. M05 covers information transmissions and delivery, beliefs with provenance, secrets through confidentiality, memories with summary lineage and retention, and directional relationships with history. Personality, values, emotions, goals, plans and thoughts (the rest of R03) belong to M07 NPC agents, which traces R02 and R03. Traceability currently lists M05 as R03 R05. On approval, the row narrows to R05 plus the relationship part of R03.
2. Deterministic rules only. M05 uses no AI. Consolidation and decay use fixed rules and templates. The MEMORY_CONSOLIDATION AI task is deferred to M06 or M07. This keeps AC02 and AC23 testable offline (R15).
3. Provenance (invariant I07). Every belief has exactly one source: a delivered transmission or a witnessed event. A database CHECK enforces this, and the service validates it too.
4. Delivery timing. A transmission has departure_minute and delivery_minute, with delivery at or after departure. Delivery runs as a scheduler job inside an M04 run (new job type DELIVER_TRANSMISSION). Its idempotency key is the transmission id, so a crash cannot create a belief twice (same pattern as AC06). Route-derived travel time is M09 (AC15) and is not part of M05.
5. Truth and false belief. A transmission carries a proposition and an optional fact_id. The belief stores is_true: true when it matches the linked canonical fact, false when it contradicts that fact, and null when no fact is linked. A rumour can therefore create a false belief (AC02). Beliefs never change canonical facts (I16: unknown is not canon).
6. Reaction gate. M05 stores and exposes knowledge. Whether an NPC reacts is decided in M07. AC02 "distant NPC cannot react until delivery" is tested in M05 as: no belief row and no visible knowledge before delivery_minute.
7. Memory retention and consolidation (draft values, see decision 9):
   - Significant memories (salience at or above 60) are retained and never decayed.
   - Minor memories (salience below 60) lose 5 salience per game day, floored at 0. At salience below 10 the status becomes decayed.
   - When a holder has 5 or more active minor memories from the same game day, they are consolidated into one summary memory. The sources become status consolidated and link to the summary through memory_lineage.
   - No row is deleted (I17). A consolidated memory takes the most restrictive visibility of its sources, so permission is preserved (AC23).
   - Decay and consolidation run as daily scheduler jobs (DECAY_MEMORIES, CONSOLIDATE_MEMORIES) inside an M04 run.
8. Relationships are directional (source to target). Six dimensions: trust, affection, fear, loyalty, resentment, respect. Each is an integer from -100 to 100. Updates use expected revision. Every change appends a relationship_history row.
9. Numeric drafts (agent best judgement, delegated by the developer). These are not approved. agents.md requires numeric scales to be reviewed before coding.
   - Confidence, reliability, salience and evidence weight: integers 0 to 100.
   - Initial belief confidence equals the transmission reliability. Each later delivery of the same proposition from a different source adds 10, capped at 100.
   - Significance threshold 60; decay 5 per day; decayed status below 10; consolidation at 5 or more minor memories per holder per day.
   - Channel set: word_of_mouth, messenger, letter.
10. Known gaps. Knowledge and memory reads do not check caller identity until M08. This is the same gap as ADR 0003 decision 5 and ADR 0004 decision 1. It must not ship before M08.

## Proposed schema (V5 migration)

Conventions follow V2 to V4: UUID keys, world_id on every world-owned row, composite (world_id, id) foreign keys, and the V3 reject trigger pattern for immutable tables.

- world_facts (id, world_id, proposition, subject_entity_id nullable, truth boolean, confidentiality CHECK public/restricted/secret, revision, created_at, updated_at). Canonical truth.
- information_transmissions (id, world_id, source_entity_id, recipient_entity_id, channel CHECK word_of_mouth/messenger/letter, proposition, fact_id nullable, reliability 0 to 100, confidentiality, departure_minute, delivery_minute CHECK delivery >= departure, status CHECK scheduled/in_transit/delivered/cancelled, delivered_run_id nullable, revision, idempotency_key unique per world). CHECK source differs from recipient.
- beliefs (id, world_id, holder_entity_id, proposition, proposition_key, fact_id nullable, is_true nullable, confidence 0 to 100, acquired_minute, source_transmission_id nullable, source_event_id nullable, revision). CHECK exactly one source is set. Unique (world_id, holder_entity_id, proposition_key).
- belief_evidence (id, world_id, belief_id, transmission_id, weight 0 to 100, created_at). Append-only. Unique (belief_id, transmission_id).
- memories (id, world_id, holder_entity_id, summary, salience 0 to 100, status CHECK active/consolidated/decayed, visibility CHECK public/restricted/secret, source_belief_id nullable, source_event_id nullable, minute, revision).
- memory_lineage (world_id, parent_memory_id, child_memory_id, primary key (parent, child)). Append-only.
- relationships (id, world_id, source_entity_id, target_entity_id, trust, affection, fear, loyalty, resentment, respect each smallint CHECK -100 to 100, revision). Unique (world_id, source_entity_id, target_entity_id). CHECK source differs from target.
- relationship_history (id, world_id, relationship_id, revision, values jsonb, changed_minute, created_at). Append-only.

Immutable tables: belief_evidence, memory_lineage, relationship_history. Mutable tables carry revision: world_facts, information_transmissions, beliefs, memories, relationships.

## Proposed API (under /api/v1/worlds/{worldId})

- POST /facts {proposition, subjectEntityId, truth, confidentiality}: 201. Creates canonical truth used for tests and for false-belief checks.
- POST /transmissions {sourceEntityId, recipientEntityId, channel, proposition, factId, reliability, confidentiality, departureMinute, deliveryMinute}: 201. Writes the transmission and a world event in one transaction. The ordinary-write guard applies (409 during an active run).
- GET /transmissions/{transmissionId}
- GET /characters/{entityId}/beliefs
- GET /characters/{entityId}/memories?cursor&limit (limit 1 to 100)
- PUT /relationships/{sourceEntityId}/{targetEntityId} {trust, affection, fear, loyalty, resentment, respect, expectedRevision}: 201 on create (expectedRevision 0), 200 on update, 409 on stale revision.
- GET /relationships?sourceEntityId=
- GET /relationships/{sourceEntityId}/{targetEntityId}/history

Delivery, decay and consolidation are not endpoints. They run only as scheduler jobs in an M04 run.

## Open questions for the developer (gate)

- Q1 Scope split for R03: relationships in M05, and personality, emotion, goals, plans and thoughts in M07. Confirm, or name a different split.
- Q2 Delivery, decay and consolidation run as scheduler jobs inside M04 runs (decision 4 and 7). Alternative: on-demand endpoints. This changes the scheduler job catalogue.
- Q3 Approve or change the numeric drafts (decision 9) and the channel set.
- Q4 Confirm that knowledge and memory reads stay open until M08 (decision 10). Alternative: block them now, which requires an identity model that does not exist yet.
- Q5 Include POST /facts in M05. Alternative: canonical facts come only from seeds or M02 entity APIs.

## Proposed acceptance tests (run only after approval)

Each test has a positive and a negative case, with actual results recorded when run.

- AC02: no belief row and no visible knowledge before delivery_minute. After delivery, a belief exists with provenance. A rumour that contradicts a fact creates a belief with is_true false. A rumour with no linked fact creates is_true null.
- AC02 (negative): a transmission between entities of different worlds is rejected (I01).
- AC23: significant memories (salience 60 or more) survive decay. Consolidated memories keep lineage links and visibility. No row is deleted, and decayed rows keep their status.
- Isolation: beliefs and memories of holder A are not returned for holder B.
- Retention: a decayed memory is marked decayed, not removed, and its salience stops at 0.
- Crash: replaying a DELIVER_TRANSMISSION job after a crash creates exactly one belief (idempotency key).
- Relationships: stale expectedRevision returns 409 and writes no history.

## Delegated gate decisions (agent, 2026-12-05)
The developer delegated these choices with "best judgement proceed as you see fit". They are recorded here so the M05 review can reverse any of them.

11. Gate questions resolved: Q1 accepted (M05 covers R05 and directional relationships of R03; personality, emotion, goals, plans and thoughts remain M07). Q3 accepted (numeric drafts in decision 9 and the channel set). Q4 accepted (knowledge and memory reads stay open until M08; same gap as ADR 0003 decision 5). Q5 accepted (POST /facts is in M05, because canonical facts are needed to test false beliefs).
12. Deviation from the proposal, Q2 (needs developer review at the M05 gate): delivery, decay and consolidation are not scheduler jobs. They are explicit transactional operations: POST /knowledge/deliveries and POST /knowledge/maintenance. Reason: the M04 driver is closed, and its queue handles only AI proposals. Adding job types would change closed M04 code. Safeguards: both operations take the world row lock and pass the ordinary-write guard (409 while a run is active), and neither may run past the world clock (I12). Delivery and maintenance are triggered by the caller, not automatically. Scheduler integration is deferred and must be decided before M07 relies on it.
13. Deviation: a transmission does not write a world event in M05 (the proposal's "writes a world event" is dropped). Reason: keeps knowledge separate from the causal ledger until links are designed. Consequence: knowledge changes are not yet in the event timeline.
14. Deviation: beliefs take provenance only from a delivered transmission. Witness-observed beliefs are deferred. Transmissions have no idempotency key; a delivery is idempotent because it moves a transmission from scheduled to delivered in one transaction.
15. Numeric behaviour as implemented: a repeat delivery of the same proposition key (fact id and claimed truth, or normalised text) reinforces the belief by 10, capped at 100, and appends a belief_evidence row. Every delivery creates a memory for the recipient, with salience from the transmission and visibility from its confidentiality. last_decay_day is set at creation, so decay starts counting from the creation day.
16. Consolidation as implemented: completed game days only (day index before the throughMinute day). A holder with 5 or more active minor memories (salience below 60) on one day gets one summary memory. Summary salience is the maximum source salience, visibility is the most restrictive source visibility, and the summary starts decay from the maintenance day so it is not decayed twice.
17. Known gaps carried forward: no caller identity (until M08), no visibility filter on reads (until M08), facts are immutable in M05 (corrections deferred to M13).
18. Closure: deviations 12, 13 and 14 accepted for M05 as implemented. Delivery and maintenance stay explicit endpoints. Scheduler integration must be decided before M07 relies on it.
19. Closure: numeric drafts in decision 9 and decision 15 and 16 accepted as working values for M05 (significance 60, decay 5 per day, decayed below 10, reinforcement 10, consolidation at 5 minor memories per day). They are re-reviewed when M07 or M08 change memory behaviour.
20. Closure: AC02 is partial in M05. M05 verifies the knowledge gate (no belief or visible knowledge before delivery, false and unknown truth). The NPC reaction half (distant NPC cannot react until delivery) completes in M07. Recorded in docs/testing/traceability.md.
21. Closure: the read-visibility gap (decisions 10 and 17) and caller identity remain open. They are blockers before any release and must close in M08.
22. Closure: M05 closed on evidence. Backend `mvn -B verify` BUILD SUCCESS, 96 tests, 0 failures, 0 errors (docs/testing/traceability.md; IMPLEMENTATION_STATUS.md). Contract contracts/openapi.yaml 0.5.0 validated: 52 paths, 64 schemas, 0 unresolved refs. Commit requires developer authorization.
