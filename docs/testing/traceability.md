# Traceability
| Milestone | Requirements | Acceptance |
|---|---|---|
| M01 | R01 R15 R19 | AC21 (invalid origin, secret logs only), AC24 (AC01 deferred to M02; AC21 upload to M06, malicious documents to M10; see docs/decisions/0001-m01-readiness-decisions.md) |
| M02 | R01 R02 R08 | AC01 (AC03 moved to M07; see docs/decisions/0002-m02-world-management-decisions.md) |
| M03 | R04 R06 R13 | AC13 (EventLedgerTest: multi-parent causality, acyclic cause ordering, causal depth 32 limit); AC04 partial in M03 (immutable effects and revision-checked writes only; pause, approval and reject complete in M04; see docs/decisions/0003-m03-events-decisions.md decision 1) |
| M04 | R04 R14 | AC04 (completes here; SchedulerTest pause, approve once, reject; approval actor is a label until M08, see docs/decisions/0004-m04-scheduler-decisions.md decision 1), AC05 (SchedulerTest recorded draw and AI output reuse), AC06 (SchedulerTest crash before inference, before commit, between jobs), AC07 (run-active block only; full protected facts remain M08). AC10 moved to M13 (restore deferred; M04 writes the snapshot only, ADR 0004 Q3) |
| M05 | R03 (directional relationships only) R05 | AC02 (knowledge gate only; NPC reaction in M07, see docs/decisions/0005-m05-knowledge-decisions.md decision 20), AC23 |
| M06 | R15 | AC11 AC21 |
| M07 | R02 R03 | AC02 (NPC reaction half, see ADR 0005 decision 20) AC03 AC14 AC23 |
| M08 | R06 | AC04 AC07 |
| M09 | R07 R08 | AC09 AC15 AC16 |
| M10 | R09 R10 R11 | AC08 AC12 AC14 AC21 |
| M11 | R10 R12 | AC17 AC18 |
| M12 | R13 | AC13 AC22 |
| M13 | R14 | AC10 AC19 |
| M14 | R18 | AC14 |
| M15 | R16 R17 R19 | AC20 AC21 AC24 |
R17 additionally verified in M15; R19 applies to every milestone. Full test mapping refined at each gate.
