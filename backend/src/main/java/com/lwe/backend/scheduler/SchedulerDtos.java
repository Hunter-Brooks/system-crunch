package com.lwe.backend.scheduler;

import com.lwe.backend.events.EventDtos.EffectRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Request and response contracts for runs, the queue and progress (ADR 0004 API section). */
public final class SchedulerDtos {

    private SchedulerDtos() {
    }

    public record CreateRunRequest(@NotNull Long expectedWorldRevision, @NotNull @Min(0) Long targetMinute) {
    }

    /** Optimistic control for pause, resume and cancel. expectedRevision is the run revision the caller holds. */
    public record RunControlRequest(@NotNull Long expectedRevision) {
    }

    /** decision is approve, reject or revise. actor is an unauthenticated label until M08 (ADR 0004 decision 1). */
    public record DecisionRequest(@NotBlank @Size(max = 16) String decision,
            @NotBlank @Size(max = 64) String actor,
            @NotNull Long expectedRevision) {
    }

    /**
     * A proposal from the provider. feasibility is rollable, impossible or guaranteed (ADR 0004 decision 2).
     * capability and difficulty (0 to 100) are required for rollable proposals; modifiers default to zero.
     * category is matched against the major-effect list (ADR 0003 decision 3).
     */
    public record Proposal(
            @NotBlank @Size(max = 64) String actionId,
            @NotBlank @Size(max = 64) String kind,
            @NotBlank @Size(max = 64) String category,
            @NotBlank @Size(max = 2000) String summary,
            @NotNull @Min(0) @Max(100) Integer significance,
            @NotBlank String visibility,
            @NotBlank String feasibility,
            @Min(0) @Max(100) Integer capability,
            @Min(0) @Max(100) Integer difficulty,
            @Min(-100) @Max(100) Integer modifiers,
            List<@Valid EffectRequest> effects) {
    }

    /** Queue job. priority is one of 10 to 90 in steps of 10. The idempotency key is unique per world. */
    public record EnqueueJobRequest(@NotBlank @Size(max = 128) String idempotencyKey,
            @NotNull @Min(0) Long dueMinute,
            @NotNull Integer priority,
            @NotNull @Valid Proposal proposal) {
    }

    /** Stored in queue_jobs.payload. revisionCount counts revise decisions on this proposal chain. */
    public record JobPayload(Proposal proposal, int revisionCount) {
    }

    public record RunView(UUID id, UUID worldId, String status, long targetMinute, long baseWorldRevision,
            long lastSequence, int jobsProcessed, int aiCalls, Map<String, Object> diagnostics, long revision) {
    }

    public record JobView(UUID id, long dueMinute, int priority, String status, int attempts, String idempotencyKey) {
    }

    /** A checkpoint. Its sequence is the SSE event id, so a reconnect can resume with Last-Event-ID. */
    public record CheckpointView(long sequence, long worldRevision, long worldMinute, UUID lastJobId) {
    }
}
