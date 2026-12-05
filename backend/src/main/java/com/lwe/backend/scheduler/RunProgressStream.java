package com.lwe.backend.scheduler;

import com.lwe.backend.scheduler.SchedulerDtos.CheckpointView;
import com.lwe.backend.scheduler.SchedulerDtos.RunView;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE progress for a run (ADR 0004 API). Each checkpoint is sent with its sequence as the SSE id. A reconnect sends
 * Last-Event-ID and receives the checkpoints after it from the database, then the current status. The stream ends
 * when the run settles or after five minutes, and the client reconnects with its last id.
 */
@Service
public class RunProgressStream {

    private static final long TIMEOUT_MILLIS = Duration.ofMinutes(5).toMillis();
    private static final long POLL_MILLIS = 200L;
    private static final Set<String> SETTLED = Set.of(
            "COMPLETED", "FAILED", "CANCELLED", "PAUSED", "APPROVAL_REQUIRED", "INTERRUPTED");

    private final RunService runs;

    public RunProgressStream(RunService runs) {
        this.runs = runs;
    }

    public SseEmitter open(UUID worldId, UUID runId, long lastEventId) {
        runs.getRun(worldId, runId);
        SseEmitter emitter = new SseEmitter(TIMEOUT_MILLIS);
        Thread.ofVirtual().name("run-progress").start(() -> pump(worldId, runId, lastEventId, emitter));
        return emitter;
    }

    private void pump(UUID worldId, UUID runId, long startAfter, SseEmitter emitter) {
        long cursor = startAfter;
        try {
            while (true) {
                RunView run = runs.getRun(worldId, runId);
                List<CheckpointView> batch = runs.checkpointsAfter(worldId, runId, cursor);
                for (CheckpointView checkpoint : batch) {
                    emitter.send(SseEmitter.event()
                            .id(String.valueOf(checkpoint.sequence()))
                            .name("checkpoint")
                            .data(checkpoint));
                    cursor = checkpoint.sequence();
                }
                if (SETTLED.contains(run.status()) && batch.isEmpty()) {
                    emitter.send(SseEmitter.event().name("status").data(run));
                    emitter.complete();
                    return;
                }
                if (batch.isEmpty()) {
                    Thread.sleep(POLL_MILLIS);
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            complete(emitter, ex);
        } catch (Exception ex) {
            complete(emitter, ex);
        }
    }

    private static void complete(SseEmitter emitter, Exception ex) {
        try {
            emitter.completeWithError(ex);
        } catch (IllegalStateException alreadyComplete) {
            // The client disconnected or the emitter timed out first.
        }
    }
}
