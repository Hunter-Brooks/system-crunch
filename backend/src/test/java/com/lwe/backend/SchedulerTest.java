package com.lwe.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lwe.backend.events.EventDtos.EffectRequest;
import com.lwe.backend.scheduler.RunDriver;
import com.lwe.backend.scheduler.RunService;
import com.lwe.backend.scheduler.SchedulerDtos.CheckpointView;
import com.lwe.backend.scheduler.SchedulerDtos.CreateRunRequest;
import com.lwe.backend.scheduler.SchedulerDtos.DecisionRequest;
import com.lwe.backend.scheduler.SchedulerDtos.EnqueueJobRequest;
import com.lwe.backend.scheduler.SchedulerDtos.JobView;
import com.lwe.backend.scheduler.SchedulerDtos.Proposal;
import com.lwe.backend.scheduler.SchedulerDtos.RunControlRequest;
import com.lwe.backend.scheduler.SchedulerDtos.RunView;
import com.lwe.backend.scheduler.SchedulerFaults;
import com.lwe.backend.scheduler.SeededDraws;
import com.lwe.backend.world.WorldDtos.FactionRequest;
import com.lwe.backend.world.WorldDtos.FactionView;
import com.lwe.backend.world.WorldRegistryService;
import com.lwe.backend.world.WorldRuleException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * M04 scheduler tests (ADR 0004). Covers AC04 (major pause, approve once, reject with no effects), AC05 (recorded draws
 * recompute and AI outputs are reused), AC06 (crashes at each step point resume without duplicate effects), AC07
 * (ordinary edits blocked while a run is active), and cancel preserving committed progress.
 * Each test creates its own world. Drives run synchronously so the outcome is deterministic.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class SchedulerTest {

    private static final long TARGET = 60L;

    @Autowired
    private RunService runs;

    @Autowired
    private RunDriver driver;

    @Autowired
    private SchedulerFaults faults;

    @Autowired
    private WorldRegistryService registry;

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void clearFaults() {
        faults.reset();
    }

    /** Asserts the run paused for a major change, approves it once, and drives the rest of the run. */
    private void approveMajorPause(UUID world, UUID runId) {
        RunView paused = runs.getRun(world, runId);
        assertThat(paused.status()).isEqualTo("APPROVAL_REQUIRED");
        runs.decide(world, runId, new DecisionRequest("approve", "developer", paused.revision()));
        driver.drive(world, runId);
    }

    @Test
    void majorProposalPausesBeforeEffectsAndApprovesExactlyOnce() {
        UUID world = newWorld();
        UUID guild = faction(world, "Guild");
        enqueue(world, "war-approve", 10L, 60, proposal("war-approve", "war", "guaranteed", null, null,
                List.of(rename(guild, "Ember Guild"))));
        RunView run = startRun(world);

        driver.drive(world, run.id());
        RunView paused = runs.getRun(world, run.id());
        assertThat(paused.status()).isEqualTo("APPROVAL_REQUIRED");
        assertThat(eventCount(world)).isZero();
        assertThat(factionName(guild)).isEqualTo("Guild");

        runs.decide(world, run.id(), new DecisionRequest("approve", "developer", paused.revision()));
        driver.drive(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("COMPLETED");
        assertThat(eventCount(world)).isEqualTo(1);
        assertThat(factionName(guild)).isEqualTo("Ember Guild");
        assertThat(approvalCount(run.id(), "approve")).isEqualTo(1);

        RunView finished = runs.getRun(world, run.id());
        assertThatThrownBy(() -> runs.decide(world, run.id(),
                new DecisionRequest("approve", "developer", finished.revision())))
                .isInstanceOfSatisfying(WorldRuleException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(approvalCount(run.id(), "approve")).isEqualTo(1);
    }

    @Test
    void rejectWritesNoEffectAndQueuesReconsiderationAfterSixtyMinutes() {
        UUID world = newWorld();
        UUID guild = faction(world, "Guild");
        JobView job = enqueue(world, "war-reject", 10L, 60, proposal("war-reject", "war", "guaranteed", null, null,
                List.of(rename(guild, "Ember Guild"))));
        RunView run = startRun(world);
        driver.drive(world, run.id());
        RunView paused = runs.getRun(world, run.id());

        RunView rejected = runs.decide(world, run.id(), new DecisionRequest("reject", "developer", paused.revision()));
        assertThat(rejected.status()).isEqualTo("RUNNING");
        assertThat(jobStatus(job.id())).isEqualTo("REJECTED");
        assertThat(approvalCount(run.id(), "reject")).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT due_minute FROM queue_jobs WHERE world_id = ? AND idempotency_key = ?",
                Long.class, world, "reconsider:" + job.id())).isEqualTo(70L);

        driver.drive(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("COMPLETED");
        assertThat(eventCount(world)).isZero();
        assertThat(factionName(guild)).isEqualTo("Guild");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM queue_jobs WHERE world_id = ? AND idempotency_key = ?",
                String.class, world, "reconsider:" + job.id())).isEqualTo("PENDING");
    }

    @Test
    void ordinaryEditsAreBlockedWhileRunAwaitsApprovalAndUnblockAfterCancel() {
        UUID world = newWorld();
        UUID guild = faction(world, "Guild");
        enqueue(world, "war-block", 10L, 60, proposal("war-block", "war", "guaranteed", null, null,
                List.of(rename(guild, "Ember Guild"))));
        RunView run = startRun(world);
        driver.drive(world, run.id());

        assertThatThrownBy(() -> registry.createFaction(world, new FactionRequest("Cult", null)))
                .isInstanceOfSatisfying(WorldRuleException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));

        RunView current = runs.getRun(world, run.id());
        RunView cancelled = runs.cancel(world, run.id(), new RunControlRequest(current.revision()));
        assertThat(cancelled.status()).isEqualTo("CANCELLED");
        assertThat(eventCount(world)).isZero();
        assertThat(registry.createFaction(world, new FactionRequest("Cult", null)).name()).isEqualTo("Cult");
    }

    @Test
    void recordedDrawRecomputesFromStoredInputsAndAiOutputIsReused() {
        UUID world = newWorld();
        UUID guild = faction(world, "Guild");
        enqueue(world, "routine-draw", 10L, 80, proposal("routine-draw", "routine", "rollable", 60, 40,
                List.of(rename(guild, "Guild Two"))));
        RunView run = startRun(world);
        driver.drive(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("COMPLETED");

        Map<String, Object> draw = jdbc.queryForMap("""
                SELECT d.draw, d.probability, d.outcome, w.world_seed
                FROM seeded_draws d JOIN worlds w ON w.id = d.world_id
                WHERE d.run_id = ? AND d.action_id = 'routine-draw'
                """, run.id());
        long seed = ((Number) draw.get("world_seed")).longValue();
        int recomputedProbability = SeededDraws.probability(60, 40, 0);
        int recomputedDraw = SeededDraws.draw(seed, "routine-draw", 0);
        assertThat(recomputedProbability).isEqualTo(70);
        assertThat(((Number) draw.get("probability")).intValue()).isEqualTo(recomputedProbability);
        assertThat(((Number) draw.get("draw")).intValue()).isEqualTo(recomputedDraw);
        assertThat(draw.get("outcome")).isEqualTo(recomputedDraw < recomputedProbability ? "success" : "failure");

        assertThat(aiCalls(run.id())).isEqualTo(1);
        assertThat(aiOutputs(run.id())).isEqualTo(1);
    }

    @Test
    void rollableProposalWithoutCapabilityIsRejectedAtEnqueue() {
        UUID world = newWorld();
        assertThatThrownBy(() -> enqueue(world, "bad-roll", 10L, 80,
                proposal("bad-roll", "routine", "rollable", null, 40, List.of())))
                .isInstanceOfSatisfying(WorldRuleException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void crashBeforeInferenceResumesWithoutDuplicateEffects() {
        UUID world = newWorld();
        UUID alpha = faction(world, "Alpha");
        UUID beta = faction(world, "Beta");
        JobView first = enqueue(world, "crash-infer-a", 10L, 80, proposal("crash-infer-a", "routine", "guaranteed",
                null, null, List.of(rename(alpha, "Alpha Prime"))));
        JobView second = enqueue(world, "crash-infer-b", 20L, 80, proposal("crash-infer-b", "routine", "guaranteed",
                null, null, List.of(archive(beta))));
        RunView run = startRun(world);

        AtomicInteger calls = new AtomicInteger();
        faults.install(point -> {
            if ("before-inference".equals(point) && calls.getAndIncrement() == 0) {
                throw new IllegalStateException("simulated crash during inference");
            }
        });
        driver.drive(world, run.id());
        RunView interrupted = runs.getRun(world, run.id());
        assertThat(interrupted.status()).isEqualTo("INTERRUPTED");
        assertThat(eventCount(world)).isZero();
        assertThat(jobStatus(first.id())).isEqualTo("PENDING");

        faults.reset();
        runs.resume(world, run.id(), new RunControlRequest(interrupted.revision()));
        driver.drive(world, run.id());
        approveMajorPause(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("COMPLETED");
        assertThat(eventCount(world)).isEqualTo(2);
        assertThat(factionName(alpha)).isEqualTo("Alpha Prime");
        assertThat(archived(beta)).isTrue();
        assertThat(eventForJob(world, first.id())).isEqualTo(1);
        assertThat(eventForJob(world, second.id())).isEqualTo(1);
        assertThat(runs.checkpointsAfter(world, run.id(), 0)).extracting(CheckpointView::sequence)
                .containsExactly(1L, 2L, 3L);
    }

    @Test
    void crashBeforeCommitReusesRecordedAiOutputOnResume() {
        UUID world = newWorld();
        UUID alpha = faction(world, "Alpha");
        UUID beta = faction(world, "Beta");
        enqueue(world, "crash-commit-a", 10L, 80, proposal("crash-commit-a", "routine", "guaranteed", null, null,
                List.of(rename(alpha, "Alpha Prime"))));
        enqueue(world, "crash-commit-b", 20L, 80, proposal("crash-commit-b", "routine", "guaranteed", null, null,
                List.of(archive(beta))));
        RunView run = startRun(world);

        AtomicInteger commits = new AtomicInteger();
        faults.install(point -> {
            if ("before-commit".equals(point) && commits.getAndIncrement() == 0) {
                throw new IllegalStateException("simulated crash before commit");
            }
        });
        driver.drive(world, run.id());
        RunView interrupted = runs.getRun(world, run.id());
        assertThat(interrupted.status()).isEqualTo("INTERRUPTED");
        assertThat(aiOutputs(run.id())).isEqualTo(1);
        assertThat(eventCount(world)).isZero();

        faults.reset();
        runs.resume(world, run.id(), new RunControlRequest(interrupted.revision()));
        driver.drive(world, run.id());
        approveMajorPause(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("COMPLETED");
        assertThat(eventCount(world)).isEqualTo(2);
        assertThat(aiCalls(run.id())).isEqualTo(2);
        assertThat(aiOutputs(run.id())).isEqualTo(2);
    }

    @Test
    void crashBetweenJobsKeepsCommittedProgressWithoutDuplicates() {
        UUID world = newWorld();
        UUID alpha = faction(world, "Alpha");
        UUID beta = faction(world, "Beta");
        enqueue(world, "between-a", 10L, 80, proposal("between-a", "routine", "guaranteed", null, null,
                List.of(rename(alpha, "Alpha Prime"))));
        enqueue(world, "between-b", 20L, 80, proposal("between-b", "routine", "guaranteed", null, null,
                List.of(archive(beta))));
        RunView run = startRun(world);

        AtomicBoolean fired = new AtomicBoolean();
        faults.install(point -> {
            if ("between-jobs".equals(point) && fired.compareAndSet(false, true)) {
                throw new IllegalStateException("simulated crash between jobs");
            }
        });
        driver.drive(world, run.id());
        RunView interrupted = runs.getRun(world, run.id());
        assertThat(interrupted.status()).isEqualTo("INTERRUPTED");
        assertThat(eventCount(world)).isEqualTo(1);

        faults.reset();
        runs.resume(world, run.id(), new RunControlRequest(interrupted.revision()));
        driver.drive(world, run.id());
        approveMajorPause(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("COMPLETED");
        assertThat(eventCount(world)).isEqualTo(2);
        assertThat(factionName(alpha)).isEqualTo("Alpha Prime");
        assertThat(archived(beta)).isTrue();
    }

    @Test
    void pauseThenCancelPreservesCommittedProgress() {
        UUID world = newWorld();
        UUID alpha = faction(world, "Alpha");
        UUID beta = faction(world, "Beta");
        enqueue(world, "pause-a", 10L, 80, proposal("pause-a", "routine", "guaranteed", null, null,
                List.of(rename(alpha, "Alpha Prime"))));
        JobView later = enqueue(world, "pause-b", 20L, 80, proposal("pause-b", "routine", "guaranteed", null, null,
                List.of(archive(beta))));
        RunView run = startRun(world);

        AtomicBoolean paused = new AtomicBoolean();
        faults.install(point -> {
            if ("between-jobs".equals(point) && paused.compareAndSet(false, true)) {
                long current = runs.getRun(world, run.id()).revision();
                runs.pause(world, run.id(), new RunControlRequest(current));
            }
        });
        driver.drive(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("PAUSED");
        assertThat(eventCount(world)).isEqualTo(1);
        assertThat(jobStatus(later.id())).isEqualTo("PENDING");

        faults.reset();
        RunView current = runs.getRun(world, run.id());
        RunView cancelled = runs.cancel(world, run.id(), new RunControlRequest(current.revision()));
        assertThat(cancelled.status()).isEqualTo("CANCELLED");
        assertThat(eventCount(world)).isEqualTo(1);
        assertThat(factionName(alpha)).isEqualTo("Alpha Prime");
        assertThat(archived(beta)).isFalse();
        assertThat(jobStatus(later.id())).isEqualTo("PENDING");
    }

    @Test
    void secondRunInSameWorldIsRejectedAndStaleRevisionIsRejected() {
        UUID world = newWorld();
        long revision = revision(world);
        runs.createRun(world, new CreateRunRequest(revision, TARGET));
        assertThatThrownBy(() -> runs.createRun(world, new CreateRunRequest(revision(world), TARGET)))
                .isInstanceOfSatisfying(WorldRuleException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));

        UUID other = newWorld();
        assertThatThrownBy(() -> runs.createRun(other, new CreateRunRequest(revision(other) + 5, TARGET)))
                .isInstanceOfSatisfying(WorldRuleException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void archiveLabelledAsRoutineStillPausesForApproval() {
        UUID world = newWorld();
        UUID beta = faction(world, "Beta");
        enqueue(world, "routine-archive", 10L, 60, proposal("routine-archive", "routine", "guaranteed", null, null,
                List.of(archive(beta))));
        RunView run = startRun(world);

        driver.drive(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("APPROVAL_REQUIRED");
        assertThat(archived(beta)).isFalse();
        assertThat(eventCount(world)).isZero();
    }

    @Test
    void severalMajorProposalsInOneRunEachRequireOneApproval() {
        UUID world = newWorld();
        UUID alpha = faction(world, "Alpha");
        UUID beta = faction(world, "Beta");
        enqueue(world, "war-one", 10L, 60, proposal("war-one", "war", "guaranteed", null, null,
                List.of(rename(alpha, "Ember Guild"))));
        enqueue(world, "transfer-two", 20L, 60, proposal("transfer-two", "territory_transfer", "guaranteed", null,
                null, List.of(archive(beta))));
        RunView run = startRun(world);

        driver.drive(world, run.id());
        runs.decide(world, run.id(),
                new DecisionRequest("approve", "developer", runs.getRun(world, run.id()).revision()));
        driver.drive(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("APPROVAL_REQUIRED");
        assertThat(factionName(alpha)).isEqualTo("Ember Guild");
        assertThat(archived(beta)).isFalse();

        runs.decide(world, run.id(),
                new DecisionRequest("approve", "developer", runs.getRun(world, run.id()).revision()));
        driver.drive(world, run.id());
        assertThat(runs.getRun(world, run.id()).status()).isEqualTo("COMPLETED");
        assertThat(archived(beta)).isTrue();
        assertThat(approvalCount(run.id(), "approve")).isEqualTo(2);
        assertThat(eventCount(world)).isEqualTo(2);
    }

    // ------------------------------------------------------------------ helpers

    private UUID newWorld() {
        return registry.createWorld("Scheduler " + UUID.randomUUID()).id();
    }

    private long revision(UUID worldId) {
        return registry.findWorld(worldId).revision();
    }

    private UUID faction(UUID worldId, String name) {
        FactionView view = registry.createFaction(worldId, new FactionRequest(name, null));
        return view.id();
    }

    private RunView startRun(UUID worldId) {
        return runs.createRun(worldId, new CreateRunRequest(revision(worldId), TARGET));
    }

    private JobView enqueue(UUID worldId, String key, long due, int priority, Proposal proposal) {
        return runs.enqueue(worldId, new EnqueueJobRequest(key, due, priority, proposal));
    }

    private static Proposal proposal(String actionId, String category, String feasibility, Integer capability,
            Integer difficulty, List<EffectRequest> effects) {
        return new Proposal(actionId, "political", category, "Summary of " + actionId, 50, "public", feasibility,
                capability, difficulty, 0, effects);
    }

    private EffectRequest rename(UUID target, String newName) {
        return new EffectRequest("entity_renamed", target, entityRevision(target), newName);
    }

    private EffectRequest archive(UUID target) {
        return new EffectRequest("entity_archived", target, entityRevision(target), null);
    }

    private long entityRevision(UUID entityId) {
        return jdbc.queryForObject("SELECT revision FROM entities WHERE id = ?", Long.class, entityId);
    }

    private int eventCount(UUID worldId) {
        return jdbc.queryForObject("SELECT count(*) FROM world_events WHERE world_id = ?", Integer.class, worldId);
    }

    private int eventForJob(UUID worldId, UUID jobId) {
        return jdbc.queryForObject("SELECT count(*) FROM world_events WHERE world_id = ? AND idempotency_key = ?",
                Integer.class, worldId, "job:" + jobId);
    }

    private String factionName(UUID entityId) {
        return jdbc.queryForObject("SELECT name FROM entities WHERE id = ?", String.class, entityId);
    }

    private boolean archived(UUID entityId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT archived FROM entities WHERE id = ?", Boolean.class,
                entityId));
    }

    private String jobStatus(UUID jobId) {
        return jdbc.queryForObject("SELECT status FROM queue_jobs WHERE id = ?", String.class, jobId);
    }

    private int approvalCount(UUID runId, String decision) {
        return jdbc.queryForObject("SELECT count(*) FROM run_approvals WHERE run_id = ? AND decision = ?",
                Integer.class, runId, decision);
    }

    private int aiCalls(UUID runId) {
        return jdbc.queryForObject("SELECT ai_calls FROM scheduler_runs WHERE id = ?", Integer.class, runId);
    }

    private int aiOutputs(UUID runId) {
        return jdbc.queryForObject("SELECT count(*) FROM ai_outputs WHERE run_id = ?", Integer.class, runId);
    }
}
