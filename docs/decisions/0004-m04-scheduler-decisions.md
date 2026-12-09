# ADR 0004: M04 scheduler decisions

Status: Approved by developer (2026-12-03) at the M04 task 1 gate. Closed by developer (2026-12-05, decision 9). M03 closed by developer (2026-12-03, ADR 0003).
Requirements: R04 R14. Acceptance: AC04 (completes here, see decision 1), AC05, AC06, AC10.

## Decisions

1. Approval identity: approve and reject endpoints take an explicit actor label (for example, developer). The origin check stays on. Real authorization is deferred to M08 Governance. This is a known gap and must not ship before M08, the same as the visibility gap in ADR 0003 decision 5.
2. Seeded resolution: the draft probability clamp(50 + capability - difficulty + modifiers, 5, 95) is adopted as drafted. Impossible and guaranteed actions bypass the roll. Only success and failure outcomes are implemented in M04. Critical and partial outcome thresholds are not built and need a separate approval with explicit values before implementation.
3. Reject: the rejected proposal is recorded as an administrative decision. Reconsideration is queued 60 game minutes after the rejected proposal's due minute. No identical proposal is issued immediately.
4. Scope: M04 includes the persistent queue, the run lifecycle (CREATED, RUNNING, PAUSED, APPROVAL_REQUIRED, INTERRUPTED, FAILED, COMPLETED, CANCELLED), pre-run snapshot, checkpoints, seeded resolution, approval and reject, and SSE progress with reconnect through persisted status and sequence. AI calls use a deterministic mock only. Live providers are M06.
5. Draft limits: adopted from ADR 0003 decision 2 (10000 jobs/run, 100 AI calls, causal depth 32, 500 jobs/timestamp, 2 retries, 3 revisions, 365 days/run). Unchanged.

## Consequences
- M04 task 2 implementation waits for approval of the schema and API proposal below. Decisions 1 to 5 do not by themselves authorize code. Each decision not listed here still needs a gate.
- Major-effect pause follows the approved list in ADR 0003 decision 3.
- No commits or pushes are authorized by this ADR.

## Proposed schema and API (draft, pending developer approval)
Not approved. No migration or endpoint code may be written until the developer approves this section or a revised version.

### Schema (proposed V4 migration)
Conventions follow V2 and V3: UUID keys, world_id on every world-owned row, composite (world_id, id) foreign keys, immutable history tables guarded by the V3 reject trigger pattern.
- worlds: add world_seed bigint. Existing rows are backfilled in the migration. Seed is set once at creation and never changed. Open question Q1.
- scheduler_runs (id, world_id, status, target_minute, base_world_revision, last_sequence, jobs_processed, ai_calls, diagnostics jsonb, revision, timestamps). Status CHECK: CREATED, RUNNING, PAUSED, APPROVAL_REQUIRED, INTERRUPTED, FAILED, COMPLETED, CANCELLED. Only one non-terminal run per world (partial unique index).
- run_snapshots (run_id primary key, world_id, world_revision, world_minute, state jsonb, state_hash text). Written once before the run starts; immutable. Open question Q2.
- queue_jobs (id, world_id, run_id, due_minute, priority CHECK in 10, 20, 30, 40, 50, 60, 70, 80, 90, insertion_seq bigserial, status, attempts CHECK <= 2 retries, payload jsonb, idempotency_key, unique (world_id, idempotency_key)). Index on (world_id, status, due_minute, priority, insertion_seq) for stable ordering. Limit 500 per timestamp is enforced in the service.
- run_checkpoints (run_id, seq, world_revision, world_minute, last_job_id, created_at, primary key (run_id, seq)). Written in the same transaction as the events it covers.
- run_approvals (id, run_id, proposal jsonb, proposal_revision, decision CHECK approve/reject/revise, actor text, decided_at). Partial unique index on run_id where decision = approve, so approval happens exactly once.
- seeded_draws (id, run_id, action_id, draw_index, algorithm_version, seed_inputs jsonb, probability, draw, outcome, unique (run_id, action_id, draw_index)).
- ai_outputs (id, run_id, job_id, provider 'mock', request_hash, response jsonb, unique (run_id, request_hash)). Exact replay reads these rows instead of calling the model.
- Effects keep the M03 idempotency key. The key is the queue job id, so a job cannot commit twice after a crash (AC06).

### API (proposed, under /api/v1/worlds/{worldId})
- POST /runs body {targetMinute, expectedWorldRevision} returns 201 with the run.
- GET /runs/{runId} returns status and last sequence.
- GET /runs/{runId}/progress is SSE. Each event carries a sequence number. Reconnect uses Last-Event-ID and the persisted sequence.
- POST /runs/{runId}/pause, /resume and /cancel. Cancel requires expectedRevision and preserves committed progress.
- POST /runs/{runId}/decisions body {decision: approve|reject|revise, actor, expectedRevision}. Actor is an unauthenticated label until M08 (decision 1).
- POST /jobs enqueues a job. Ordinary world CRUD returns 409 while a run is non-terminal (AC07 ordinary-edit block; see Q4).
- Restore endpoint: not proposed here. See Q3.

### Open questions (answered by developer 2026-12-03; overall schema and API approval still pending)
- Q1 Seed storage: answered A. worlds.world_seed bigint, set at creation, never changed, backfilled in the migration.
- Q2 Snapshot form: answered full state jsonb plus hash.
- Q3 Restore (AC10): answered defer the restore endpoint to M13. M04 tests only the snapshot write.
- Q4 CRUD block: answered yes. Ordinary world CRUD returns 409 while a run is non-terminal, in M04.
- Approved by developer (2026-12-03): full M04 schema and API section, including Q1-Q4 answers. Migration and endpoint code may now be written as M04 task 2.

## Amendment (2026-12-03): decisions on M04 open items
The developer delegated these two choices to the agent ("best judgement"). They amend the approved schema and are recorded here.

6. Major-effect pause (ADR 0003 decision 3): a proposal is major if its category is on the approved major list, or if any of its effects is `entity_archived`. The check runs on the whole proposal, not only on the category label. This closes the gap where a provider could label a major change as minor. The pause still happens before effects are committed.
7. Approval count per run: the one-approval-per-run unique index `run_approvals_one_approve_per_run` is removed from V4. A run may contain several major proposals, and each one requires its own approval. The pending-per-run index stays. This supersedes the "approval happens exactly once" wording in the schema section above. Each approval is still recorded once per proposal and never replayed.

Test status (2026-12-05, Docker Desktop running): `SchedulerTest` gained two tests (archive labelled as routine still pauses; several major proposals in one run each need one approval). Three crash tests whose second job archives a faction now assert the approval pause and approve it once. `SchedulerTest` 12 of 12 pass, and `mvn -B verify` in backend/ passes (see IMPLEMENTATION_STATUS.md).

8. Contract and traceability (2026-12-05): `contracts/openapi.yaml` types the M04 run, job, decision and SSE endpoints under /api/v1/worlds/{id}, as approved in the API section above. The draft simulation-runs and approvals entries are replaced by these. Traceability M04 lists AC04, AC05, AC06 and AC07 (run-active block only). AC10 moves to M13, because restore is deferred (Q3) and M04 writes only the snapshot.
9. Closure (2026-12-05, developer approved closure of M04). Evidence: commit a8f0e01 on origin/main; `mvn -B verify` in backend/ before the commit: BUILD SUCCESS, 81 tests, 0 failures, 0 errors. Known gaps carried forward, not closed here: approval actor is an unauthenticated label (decision 1, until M08); visibility is not enforced (ADR 0003 decision 5, until M08).
10. Critical and partial outcome thresholds remain unbuilt. Under the developer's "best judgement" instruction, no values were chosen: decision 2 requires explicit values, and no M04 or M05 acceptance criterion depends on them. They need a separate approval before any milestone that uses partial or critical outcomes.
