package com.lwe.backend.scheduler;

import com.lwe.backend.scheduler.RunStepExecutor.Claim;
import com.lwe.backend.scheduler.RunStepExecutor.Commit;
import com.lwe.backend.scheduler.SchedulerDtos.Proposal;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

/**
 * Drives a run from its current position until it pauses, waits for approval, completes, or fails. Each step is its
 * own transaction. An exception interrupts the run; resuming continues from the last committed checkpoint (AC06).
 */
@Service
public class RunDriver implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RunDriver.class);

    private final ExecutorService workers = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "scheduler-run");
        thread.setDaemon(true);
        return thread;
    });

    private final RunStepExecutor executor;
    private final RunStore store;
    private final ProposalProvider provider;
    private final SchedulerFaults faults;

    public RunDriver(RunStepExecutor executor, RunStore store, ProposalProvider provider, SchedulerFaults faults) {
        this.executor = executor;
        this.store = store;
        this.provider = provider;
        this.faults = faults;
    }

    /** Starts driving on a worker thread. Safe to call for any run state: a run that cannot proceed returns at once. */
    public void start(UUID worldId, UUID runId) {
        workers.execute(() -> drive(worldId, runId));
    }

    /** Drives synchronously. Used by the worker and by tests. */
    public void drive(UUID worldId, UUID runId) {
        UUID inFlight = null;
        try {
            executor.activate(worldId, runId);
            while (true) {
                Optional<Claim> next = executor.claimNext(worldId, runId);
                if (next.isEmpty()) {
                    return;
                }
                Claim claim = next.get();
                inFlight = claim.jobId();
                Proposal proposal = proposalFor(worldId, runId, claim);
                if (proposal == null) {
                    return;
                }
                Commit outcome = executor.commit(worldId, runId, claim.jobId(), proposal, false);
                inFlight = null;
                if (outcome != Commit.COMMITTED) {
                    return;
                }
                faults.at("between-jobs");
            }
        } catch (RuntimeException ex) {
            String reason = ex.getClass().getSimpleName();
            log.warn("Scheduler run {} interrupted: {}", runId, reason);
            executor.interrupt(worldId, runId, inFlight, reason);
        }
    }

    /**
     * Returns the proposal for a claimed job. A recorded output is reused, so replay makes no new AI call. A fresh call
     * is counted against the run budget and recorded before the effects are committed. Returns null when the run
     * stopped (AI budget spent or no longer running).
     */
    private Proposal proposalFor(UUID worldId, UUID runId, Claim claim) {
        Proposal request = claim.payload().proposal();
        String requestHash = SeededDraws.sha256Hex(claim.jobId() + "\n" + store.json(request));
        Optional<Proposal> recorded = executor.recordedProposal(runId, requestHash);
        if (recorded.isPresent()) {
            return recorded.get();
        }
        if (!executor.reserveAiCall(worldId, runId)) {
            return null;
        }
        faults.at("before-inference");
        Proposal fresh = provider.propose(request);
        faults.at("before-record");
        executor.recordProposal(worldId, runId, claim.jobId(), requestHash, provider.name(), fresh);
        return fresh;
    }

    @Override
    public void destroy() {
        workers.shutdownNow();
    }
}
