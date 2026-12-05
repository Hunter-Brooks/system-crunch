package com.lwe.backend.scheduler;

import com.lwe.backend.events.EventDtos.CreateEventRequest;
import com.lwe.backend.events.EventDtos.EffectRequest;
import com.lwe.backend.events.EventLedgerService;
import com.lwe.backend.scheduler.RunStore.JobRow;
import com.lwe.backend.scheduler.RunStore.RunState;
import com.lwe.backend.scheduler.SchedulerDtos.JobPayload;
import com.lwe.backend.scheduler.SchedulerDtos.Proposal;
import com.lwe.backend.world.WorldWriteGuard;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional steps of a run (ADR 0004 execution). The driver calls these one at a time. Each method is one
 * transaction, so a crash leaves either the whole step or none of it. Inference happens outside these steps.
 */
@Service
public class RunStepExecutor {

    public enum Commit {
        COMMITTED, AWAITING_APPROVAL, STOPPED
    }

    /** A job claimed for processing. */
    public record Claim(UUID jobId, long dueMinute, JobPayload payload) {
    }

    private final JdbcTemplate jdbc;
    private final RunStore store;
    private final EventLedgerService ledger;
    private final WorldWriteGuard guard;
    private final SchedulerFaults faults;

    public RunStepExecutor(JdbcTemplate jdbc, RunStore store, EventLedgerService ledger, WorldWriteGuard guard,
            SchedulerFaults faults) {
        this.jdbc = jdbc;
        this.store = store;
        this.ledger = ledger;
        this.guard = guard;
        this.faults = faults;
    }

    /** CREATED becomes RUNNING. Calling it on a run that is already running does nothing. */
    @Transactional
    public void activate(UUID worldId, UUID runId) {
        jdbc.update("""
                UPDATE scheduler_runs SET status = 'RUNNING', revision = revision + 1, updated_at = now()
                WHERE id = ? AND world_id = ? AND status = 'CREATED'
                """, runId, worldId);
    }

    /**
     * Claims the next pending job due by the target, in stable order (due minute, priority, insertion sequence).
     * Returns empty when the run is no longer running or another claim is in flight. When no job is due, the run
     * completes and the clock advances to the target.
     */
    @Transactional
    public Optional<Claim> claimNext(UUID worldId, UUID runId) {
        RunState run = store.lockRun(worldId, runId);
        if (!"RUNNING".equals(run.status())) {
            return Optional.empty();
        }
        if (run.jobsProcessed() >= SchedulerLimits.MAX_JOBS_PER_RUN) {
            store.setStatus(runId, "PAUSED", Map.of("reason", "job_limit", "limit", SchedulerLimits.MAX_JOBS_PER_RUN));
            return Optional.empty();
        }
        Integer inFlight = jdbc.queryForObject(
                "SELECT count(*) FROM queue_jobs WHERE world_id = ? AND run_id = ? AND status = 'CLAIMED'",
                Integer.class, worldId, runId);
        if (inFlight != null && inFlight > 0) {
            return Optional.empty();
        }
        List<Claim> next = jdbc.query("""
                SELECT id, due_minute, payload::text AS payload FROM queue_jobs
                WHERE world_id = ? AND status = 'PENDING' AND due_minute <= ?
                ORDER BY due_minute, priority, insertion_seq
                LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (rs, n) -> new Claim(rs.getObject("id", UUID.class), rs.getLong("due_minute"),
                store.parse(rs.getString("payload"), JobPayload.class)), worldId, run.targetMinute());
        if (next.isEmpty()) {
            complete(run);
            return Optional.empty();
        }
        Claim claim = next.get(0);
        jdbc.update("UPDATE queue_jobs SET status = 'CLAIMED', run_id = ?, updated_at = now() WHERE id = ?",
                runId, claim.jobId());
        return Optional.of(claim);
    }

    /** Returns the proposal already recorded for this request, if any (AC05, AC06). */
    @Transactional(readOnly = true)
    public Optional<Proposal> recordedProposal(UUID runId, String requestHash) {
        List<String> rows = jdbc.query("SELECT response::text FROM ai_outputs WHERE run_id = ? AND request_hash = ?",
                (rs, n) -> rs.getString(1), runId, requestHash);
        return rows.isEmpty() ? Optional.empty() : Optional.of(store.parse(rows.get(0), Proposal.class));
    }

    /**
     * Reserves one fresh AI call against the run budget. Returns false when the run is not running or the budget is
     * spent. In the second case the run pauses with diagnostics and no job is discarded.
     */
    @Transactional
    public boolean reserveAiCall(UUID worldId, UUID runId) {
        RunState run = store.lockRun(worldId, runId);
        if (!"RUNNING".equals(run.status())) {
            return false;
        }
        if (run.aiCalls() >= SchedulerLimits.MAX_AI_CALLS) {
            store.setStatus(runId, "PAUSED", Map.of("reason", "ai_call_limit", "limit", SchedulerLimits.MAX_AI_CALLS));
            return false;
        }
        store.addAiCall(runId);
        return true;
    }

    @Transactional
    public void recordProposal(UUID worldId, UUID runId, UUID jobId, String requestHash, String provider,
            Proposal response) {
        jdbc.update("""
                INSERT INTO ai_outputs (id, world_id, run_id, job_id, provider, request_hash, response)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, UUID.randomUUID(), worldId, runId, jobId, provider, requestHash, store.json(response));
    }

    /**
     * Commits one claimed proposal: a major category pauses for approval first (ADR 0003 decision 3). Otherwise the
     * seeded draw is recorded, the event and its effects are written through the ledger, the job becomes DONE, and
     * a checkpoint is written, all in this transaction.
     */
    @Transactional
    public Commit commit(UUID worldId, UUID runId, UUID jobId, Proposal proposal, boolean approved) {
        RunState run = store.lockRun(worldId, runId);
        if (!"RUNNING".equals(run.status())) {
            return Commit.STOPPED;
        }
        JobRow job = store.lockJob(worldId, jobId);
        if (!"CLAIMED".equals(job.status())) {
            return Commit.STOPPED;
        }
        if (!approved && MajorEffectPolicy.isMajor(proposal)) {
            long revision = lockWorldRevision(worldId);
            jdbc.update("""
                    INSERT INTO run_approvals (id, world_id, run_id, job_id, proposal, proposal_revision)
                    VALUES (?, ?, ?, ?, ?::jsonb, ?)
                    """, UUID.randomUUID(), worldId, runId, jobId, store.json(proposal), revision);
            store.setStatus(runId, "APPROVAL_REQUIRED",
                    Map.of("reason", "major_effect", "category", proposal.category(), "jobId", jobId.toString()));
            return Commit.AWAITING_APPROVAL;
        }

        faults.at("before-commit");
        long revision = lockWorldRevision(worldId);
        String outcome = recordDraw(worldId, runId, jobId, proposal);
        boolean applies = "success".equals(outcome) || "guaranteed".equals(outcome);
        List<EffectRequest> effects = applies && proposal.effects() != null ? proposal.effects() : List.of();
        CreateEventRequest event = new CreateEventRequest(revision, "job:" + jobId, proposal.kind(),
                proposal.summary(), job.dueMinute(), proposal.significance(), proposal.visibility(),
                List.of(), List.of(), effects);
        guard.asSchedulerWriter(() -> ledger.createEvent(worldId, event));

        jdbc.update("UPDATE queue_jobs SET status = 'DONE', updated_at = now() WHERE world_id = ? AND id = ?",
                worldId, jobId);
        jdbc.update("UPDATE worlds SET world_minute = GREATEST(world_minute, ?) WHERE id = ?",
                job.dueMinute(), worldId);
        store.addJobProcessed(runId);
        store.checkpoint(worldId, runId, jobId);
        return Commit.COMMITTED;
    }

    /**
     * Ends a failed step. The claimed job, if any, returns to PENDING with one more attempt. After three attempts it is
     * FAILED and kept. The run becomes INTERRUPTED (or FAILED when its job failed) with diagnostics. Nothing is discarded.
     */
    @Transactional
    public void interrupt(UUID worldId, UUID runId, UUID jobId, String reason) {
        RunState run = store.lockRun(worldId, runId);
        String jobStatus = null;
        if (jobId != null) {
            List<Integer> attempts = jdbc.query(
                    "SELECT attempts FROM queue_jobs WHERE world_id = ? AND id = ? AND status = 'CLAIMED' FOR UPDATE",
                    (rs, n) -> rs.getInt(1), worldId, jobId);
            if (!attempts.isEmpty()) {
                int next = attempts.get(0) + 1;
                jobStatus = next >= SchedulerLimits.MAX_ATTEMPTS ? "FAILED" : "PENDING";
                jdbc.update("UPDATE queue_jobs SET attempts = ?, status = ?, updated_at = now() WHERE world_id = ? AND id = ?",
                        next, jobStatus, worldId, jobId);
            }
        }
        if ("RUNNING".equals(run.status())) {
            String status = "FAILED".equals(jobStatus) ? "FAILED" : "INTERRUPTED";
            store.setStatus(runId, status, Map.of("reason", "error", "exception", reason,
                    "jobId", jobId == null ? "none" : jobId.toString()));
        }
    }

    /** Applies an approved proposal. Called from the approval transaction, so it commits or rolls back with it. */
    Commit commitApproved(UUID worldId, UUID runId, UUID jobId, Proposal proposal) {
        return commit(worldId, runId, jobId, proposal, true);
    }

    private void complete(RunState run) {
        long minute = jdbc.queryForObject("SELECT world_minute FROM worlds WHERE id = ? FOR UPDATE", Long.class,
                run.worldId());
        if (run.targetMinute() > minute) {
            jdbc.update("UPDATE worlds SET world_minute = ?, revision = revision + 1, updated_at = now() WHERE id = ?",
                    run.targetMinute(), run.worldId());
        }
        store.checkpoint(run.worldId(), run.id(), null);
        store.setStatus(run.id(), "COMPLETED", Map.of());
    }

    private long lockWorldRevision(UUID worldId) {
        return jdbc.queryForObject("SELECT revision FROM worlds WHERE id = ? FOR UPDATE", Long.class, worldId);
    }

    /** Records the draw (or the bypass) and returns the outcome: success, failure, impossible or guaranteed. */
    private String recordDraw(UUID worldId, UUID runId, UUID jobId, Proposal proposal) {
        long worldSeed = jdbc.queryForObject("SELECT world_seed FROM worlds WHERE id = ?", Long.class, worldId);
        Integer existing = jdbc.queryForObject("SELECT count(*) FROM seeded_draws WHERE run_id = ? AND action_id = ?",
                Integer.class, runId, proposal.actionId());
        int drawIndex = existing == null ? 0 : existing;

        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("worldSeed", worldSeed);
        inputs.put("actionId", proposal.actionId());
        inputs.put("drawIndex", drawIndex);
        String outcome;
        Integer probability = null;
        Integer draw = null;
        switch (proposal.feasibility()) {
            case "impossible" -> outcome = "impossible";
            case "guaranteed" -> outcome = "guaranteed";
            case "rollable" -> {
                int capability = proposal.capability();
                int difficulty = proposal.difficulty();
                int modifiers = proposal.modifiers() == null ? 0 : proposal.modifiers();
                inputs.put("capability", capability);
                inputs.put("difficulty", difficulty);
                inputs.put("modifiers", modifiers);
                probability = SeededDraws.probability(capability, difficulty, modifiers);
                draw = SeededDraws.draw(worldSeed, proposal.actionId(), drawIndex);
                outcome = SeededDraws.succeeds(draw, probability) ? "success" : "failure";
            }
            default -> throw new IllegalStateException("Unknown feasibility");
        }
        jdbc.update("""
                INSERT INTO seeded_draws (id, world_id, run_id, job_id, action_id, draw_index, algorithm_version,
                    seed_inputs, probability, draw, outcome)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
                """, UUID.randomUUID(), worldId, runId, jobId, proposal.actionId(), drawIndex,
                SeededDraws.ALGORITHM_VERSION, store.json(inputs), probability, draw, outcome);
        return outcome;
    }
}
