package com.lwe.backend.scheduler;

import com.lwe.backend.events.EventDtos.EffectRequest;
import com.lwe.backend.scheduler.RunStepExecutor.Commit;
import com.lwe.backend.scheduler.RunStore.JobRow;
import com.lwe.backend.scheduler.RunStore.RunState;
import com.lwe.backend.scheduler.SchedulerDtos.CheckpointView;
import com.lwe.backend.scheduler.SchedulerDtos.CreateRunRequest;
import com.lwe.backend.scheduler.SchedulerDtos.DecisionRequest;
import com.lwe.backend.scheduler.SchedulerDtos.EnqueueJobRequest;
import com.lwe.backend.scheduler.SchedulerDtos.JobPayload;
import com.lwe.backend.scheduler.SchedulerDtos.JobView;
import com.lwe.backend.scheduler.SchedulerDtos.Proposal;
import com.lwe.backend.scheduler.SchedulerDtos.RunControlRequest;
import com.lwe.backend.scheduler.SchedulerDtos.RunView;
import com.lwe.backend.world.WorldRuleException;
import com.lwe.backend.world.WorldWriteGuard;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Run lifecycle, queue and approvals (ADR 0004). Every public write is one transaction and checks the run revision
 * first. Execution itself is driven by {@link RunDriver} after the transaction commits.
 */
@Service
public class RunService {

    private static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "CANCELLED");
    private static final Set<Integer> PRIORITIES = Set.of(10, 20, 30, 40, 50, 60, 70, 80, 90);
    private static final Set<String> FEASIBILITY = Set.of("rollable", "impossible", "guaranteed");
    private static final Set<String> VISIBILITY = Set.of("public", "restricted", "secret");
    private static final Set<String> DECISIONS = Set.of("approve", "reject", "revise");
    private static final Set<String> EFFECT_TYPES = Set.of("entity_renamed", "entity_archived");
    private static final int CHECKPOINT_PAGE = 200;

    /** A pending approval for a run. */
    private record Pending(UUID approvalId, UUID jobId, Proposal proposal, long proposalRevision) {
    }

    /** Current world position, read under the world row lock. */
    private record WorldPosition(long revision, long minute, long seed) {
    }

    private final JdbcTemplate jdbc;
    private final RunStore store;
    private final RunStepExecutor executor;
    private final WorldWriteGuard guard;

    public RunService(JdbcTemplate jdbc, RunStore store, RunStepExecutor executor, WorldWriteGuard guard) {
        this.jdbc = jdbc;
        this.store = store;
        this.executor = executor;
        this.guard = guard;
    }

    /**
     * Creates a run in CREATED with a pre-run snapshot (ADR 0004 Q2). The world row lock keeps the snapshot consistent:
     * ordinary edits take a shared lock on the same row before they check for an active run.
     */
    @Transactional
    public RunView createRun(UUID worldId, CreateRunRequest req) {
        WorldPosition position = lockWorld(worldId);
        if (req.expectedWorldRevision() != position.revision()) {
            throw WorldRuleException.conflict("World revision mismatch");
        }
        long target = req.targetMinute();
        if (target < position.minute()) {
            throw WorldRuleException.unprocessable("Target minute is before the current world minute");
        }
        if (target - position.minute() > SchedulerLimits.MAX_RUN_MINUTES) {
            throw WorldRuleException.unprocessable("A run may advance at most 365 days");
        }
        Integer open = jdbc.queryForObject("""
                SELECT count(*) FROM scheduler_runs
                WHERE world_id = ? AND status NOT IN ('COMPLETED', 'FAILED', 'CANCELLED')
                """, Integer.class, worldId);
        if (open != null && open > 0) {
            throw WorldRuleException.conflict("A run is already active for this world");
        }

        List<Map<String, Object>> entities = jdbc.queryForList(
                "SELECT id, kind, name, archived, revision FROM entities WHERE world_id = ? ORDER BY id", worldId);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("worldRevision", position.revision());
        state.put("worldMinute", position.minute());
        state.put("worldSeed", position.seed());
        state.put("entities", entities);
        String stateJson = store.json(state);

        UUID runId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO scheduler_runs (id, world_id, status, target_minute, base_world_revision, diagnostics)
                VALUES (?, ?, 'CREATED', ?, ?, '{}'::jsonb)
                """, runId, worldId, target, position.revision());
        jdbc.update("""
                INSERT INTO run_snapshots (run_id, world_id, world_revision, world_minute, state, state_hash)
                VALUES (?, ?, ?, ?, ?::jsonb, ?)
                """, runId, worldId, position.revision(), position.minute(), stateJson,
                SeededDraws.sha256Hex(stateJson));
        return store.view(worldId, runId);
    }

    @Transactional(readOnly = true)
    public RunView getRun(UUID worldId, UUID runId) {
        return store.view(worldId, runId);
    }

    /** Checkpoints after a sequence, for SSE replay (AC06). */
    @Transactional(readOnly = true)
    public List<CheckpointView> checkpointsAfter(UUID worldId, UUID runId, long afterSequence) {
        store.view(worldId, runId);
        return jdbc.query("""
                SELECT seq, world_revision, world_minute, last_job_id FROM run_checkpoints
                WHERE world_id = ? AND run_id = ? AND seq > ? ORDER BY seq LIMIT ?
                """, (rs, n) -> new CheckpointView(rs.getLong("seq"), rs.getLong("world_revision"),
                rs.getLong("world_minute"), rs.getObject("last_job_id", UUID.class)),
                worldId, runId, afterSequence, CHECKPOINT_PAGE);
    }

    @Transactional
    public RunView pause(UUID worldId, UUID runId, RunControlRequest req) {
        RunState run = requireRevision(store.lockRun(worldId, runId), req.expectedRevision());
        if (!"RUNNING".equals(run.status())) {
            throw WorldRuleException.conflict("Only a running run can be paused");
        }
        store.setStatus(runId, "PAUSED", Map.of("reason", "operator_pause"));
        return store.view(worldId, runId);
    }

    /** Resumes from PAUSED or INTERRUPTED. Claims left by an earlier step return to PENDING first. */
    @Transactional
    public RunView resume(UUID worldId, UUID runId, RunControlRequest req) {
        RunState run = requireRevision(store.lockRun(worldId, runId), req.expectedRevision());
        if (!"PAUSED".equals(run.status()) && !"INTERRUPTED".equals(run.status())) {
            throw WorldRuleException.conflict("Only a paused or interrupted run can be resumed");
        }
        releaseClaims(worldId, runId);
        store.setStatus(runId, "RUNNING", Map.of());
        return store.view(worldId, runId);
    }

    /** Cancels a non-terminal run. Committed progress is kept. Restore is separate (ADR 0004 Q3, deferred to M13). */
    @Transactional
    public RunView cancel(UUID worldId, UUID runId, RunControlRequest req) {
        RunState run = requireRevision(store.lockRun(worldId, runId), req.expectedRevision());
        if (TERMINAL.contains(run.status())) {
            throw WorldRuleException.conflict("Run is already finished");
        }
        releaseClaims(worldId, runId);
        store.setStatus(runId, "CANCELLED", Map.of("reason", "operator_cancel"));
        return store.view(worldId, runId);
    }

    /**
     * approve revalidates the world revision and commits the proposal once (the approval row is decided once).
     * reject records the decision, keeps the job as REJECTED, and queues reconsideration 60 minutes later.
     * revise records the decision and queues a new proposal, up to three revisions.
     */
    @Transactional
    public RunView decide(UUID worldId, UUID runId, DecisionRequest req) {
        RunState run = requireRevision(store.lockRun(worldId, runId), req.expectedRevision());
        if (!"APPROVAL_REQUIRED".equals(run.status())) {
            throw WorldRuleException.conflict("Run is not waiting for an approval");
        }
        String decision = req.decision();
        if (!DECISIONS.contains(decision)) {
            throw WorldRuleException.badRequest("decision must be approve, reject or revise");
        }
        Pending pending = loadPending(worldId, runId);
        JobRow job = store.lockJob(worldId, pending.jobId());

        switch (decision) {
            case "approve" -> {
                long worldRevision = currentWorldRevision(worldId);
                if (worldRevision != pending.proposalRevision()) {
                    throw WorldRuleException.conflict("World changed since the proposal; reject or revise it");
                }
                recordDecision(pending.approvalId(), decision, req.actor());
                store.setStatus(runId, "RUNNING", Map.of());
                Commit outcome = executor.commitApproved(worldId, runId, pending.jobId(), pending.proposal());
                if (outcome != Commit.COMMITTED) {
                    throw new IllegalStateException("Approved proposal did not commit");
                }
            }
            case "reject" -> {
                recordDecision(pending.approvalId(), decision, req.actor());
                jdbc.update("UPDATE queue_jobs SET status = 'REJECTED', updated_at = now() WHERE world_id = ? AND id = ?",
                        worldId, job.id());
                store.insertJob(UUID.randomUUID(), worldId, runId,
                        job.dueMinute() + SchedulerLimits.RECONSIDER_DELAY_MINUTES, job.priority(),
                        "reconsider:" + job.id(), job.payload());
                store.checkpoint(worldId, runId, job.id());
                store.setStatus(runId, "RUNNING", Map.of());
            }
            default -> {
                JobPayload payload = job.payload();
                if (payload.revisionCount() + 1 > SchedulerLimits.MAX_REVISIONS) {
                    throw WorldRuleException.unprocessable("Revision limit reached for this proposal");
                }
                recordDecision(pending.approvalId(), decision, req.actor());
                jdbc.update("UPDATE queue_jobs SET status = 'REVISED', updated_at = now() WHERE world_id = ? AND id = ?",
                        worldId, job.id());
                store.insertJob(UUID.randomUUID(), worldId, runId, job.dueMinute(), job.priority(),
                        "revise:" + job.id(), new JobPayload(payload.proposal(), payload.revisionCount() + 1));
                store.checkpoint(worldId, runId, job.id());
                store.setStatus(runId, "RUNNING", Map.of());
            }
        }
        return store.view(worldId, runId);
    }

    /**
     * Enqueues a job outside any run. Blocked while a run is active (AC07). The per-timestamp limit is checked here.
     */
    @Transactional
    public JobView enqueue(UUID worldId, EnqueueJobRequest req) {
        guard.requireOrdinaryWriteAllowed(worldId);
        int priority = req.priority();
        if (!PRIORITIES.contains(priority)) {
            throw WorldRuleException.badRequest("priority must be one of 10, 20, 30, 40, 50, 60, 70, 80 or 90");
        }
        validateProposal(req.proposal());
        long due = req.dueMinute();
        Integer sameTime = jdbc.queryForObject(
                "SELECT count(*) FROM queue_jobs WHERE world_id = ? AND due_minute = ?", Integer.class, worldId, due);
        if (sameTime != null && sameTime >= SchedulerLimits.JOBS_PER_TIMESTAMP) {
            throw WorldRuleException.unprocessable("At most 500 jobs may be due at the same minute");
        }
        Integer duplicate = jdbc.queryForObject(
                "SELECT count(*) FROM queue_jobs WHERE world_id = ? AND idempotency_key = ?",
                Integer.class, worldId, req.idempotencyKey());
        if (duplicate != null && duplicate > 0) {
            throw WorldRuleException.conflict("Idempotency key already used in this world");
        }
        UUID id = UUID.randomUUID();
        store.insertJob(id, worldId, null, due, priority, req.idempotencyKey(), new JobPayload(req.proposal(), 0));
        return new JobView(id, due, priority, "PENDING", 0, req.idempotencyKey());
    }

    private WorldPosition lockWorld(UUID worldId) {
        List<WorldPosition> rows = jdbc.query(
                "SELECT revision, world_minute, world_seed FROM worlds WHERE id = ? FOR UPDATE",
                (rs, n) -> new WorldPosition(rs.getLong("revision"), rs.getLong("world_minute"),
                        rs.getLong("world_seed")), worldId);
        if (rows.isEmpty()) {
            throw WorldRuleException.notFound("World not found");
        }
        return rows.get(0);
    }

    private long currentWorldRevision(UUID worldId) {
        return jdbc.queryForObject("SELECT revision FROM worlds WHERE id = ?", Long.class, worldId);
    }

    private Pending loadPending(UUID worldId, UUID runId) {
        List<Pending> rows = jdbc.query("""
                SELECT id, job_id, proposal::text AS proposal, proposal_revision
                FROM run_approvals WHERE world_id = ? AND run_id = ? AND decision IS NULL
                """, (rs, n) -> new Pending(rs.getObject("id", UUID.class), rs.getObject("job_id", UUID.class),
                store.parse(rs.getString("proposal"), Proposal.class), rs.getLong("proposal_revision")),
                worldId, runId);
        if (rows.isEmpty()) {
            throw WorldRuleException.conflict("No pending approval for this run");
        }
        return rows.get(0);
    }

    private void recordDecision(UUID approvalId, String decision, String actor) {
        jdbc.update("UPDATE run_approvals SET decision = ?, actor = ?, decided_at = now() WHERE id = ?",
                decision, actor, approvalId);
    }

    private void releaseClaims(UUID worldId, UUID runId) {
        jdbc.update("""
                UPDATE queue_jobs SET status = 'PENDING', updated_at = now()
                WHERE world_id = ? AND run_id = ? AND status = 'CLAIMED'
                """, worldId, runId);
    }

    private static RunState requireRevision(RunState run, long expectedRevision) {
        if (run.revision() != expectedRevision) {
            throw WorldRuleException.conflict("Run revision mismatch");
        }
        return run;
    }

    private void validateProposal(Proposal p) {
        if (!FEASIBILITY.contains(p.feasibility())) {
            throw WorldRuleException.badRequest("feasibility must be rollable, impossible or guaranteed");
        }
        if (!VISIBILITY.contains(p.visibility())) {
            throw WorldRuleException.badRequest("visibility must be public, restricted or secret");
        }
        if ("rollable".equals(p.feasibility()) && (p.capability() == null || p.difficulty() == null)) {
            throw WorldRuleException.badRequest("rollable proposals need capability and difficulty");
        }
        if (p.effects() == null) {
            return;
        }
        for (EffectRequest effect : p.effects()) {
            if (!EFFECT_TYPES.contains(effect.type())) {
                throw WorldRuleException.unprocessable(
                        "Unsupported effect type; the closed catalog is entity_renamed and entity_archived");
            }
            boolean rename = "entity_renamed".equals(effect.type());
            if (rename && (effect.newName() == null || effect.newName().isBlank())) {
                throw WorldRuleException.badRequest("entity_renamed requires a newName");
            }
            if (!rename && effect.newName() != null) {
                throw WorldRuleException.badRequest("entity_archived must not carry a newName");
            }
        }
    }
}
