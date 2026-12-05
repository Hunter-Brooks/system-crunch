package com.lwe.backend.events;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

/** Request and response contracts for the immutable event ledger (ADR 0003 decisions 5-8). */
public final class EventDtos {

    private EventDtos() {
    }

    /**
     * Records one event with its participants, causes and effects in a single write (I15).
     * visibility is public, restricted or secret; significance is 0 to 100; participant roles are actor, target or witness.
     */
    public record CreateEventRequest(
            @NotNull Long expectedWorldRevision,
            @NotBlank @Size(max = 128) String idempotencyKey,
            @NotBlank @Size(max = 64) String kind,
            @NotBlank @Size(max = 2000) String summary,
            @NotNull @Min(0) Long occurredAtMinute,
            @NotNull @Min(0) @Max(100) Integer significance,
            @NotBlank String visibility,
            List<@Valid ParticipantRequest> participants,
            List<UUID> causeEventIds,
            List<@Valid EffectRequest> effects) {
    }

    public record ParticipantRequest(@NotNull UUID entityId, @NotBlank String role) {
    }

    /**
     * type is entity_renamed (requires newName) or entity_archived (forbids newName).
     * expectedRevision is the target entity revision the caller holds; the write fails if it differs.
     */
    public record EffectRequest(@NotBlank String type, @NotNull UUID targetEntityId,
            @NotNull Long expectedRevision, @Size(max = 200) String newName) {
    }

    public record EventView(UUID id, long sequenceNo, long occurredAtMinute, String kind, String summary,
            int significance, String visibility, int causalDepth) {
    }

    public record ParticipantView(UUID entityId, String role) {
    }

    public record EffectView(int ordinal, String type, UUID targetEntityId, long revisionBefore, long revisionAfter,
            String newName) {
    }

    public record EventDetailView(EventView event, List<ParticipantView> participants, List<UUID> causeEventIds,
            List<EffectView> effects) {
    }

    /** worldRevision is the world revision after the write. */
    public record CreatedEventView(EventDetailView event, long worldRevision) {
    }

    public record AncestorView(UUID eventId, long sequenceNo, int distance) {
    }

    /** Every ancestor reachable through causes, with its shortest distance in edges from the requested event. */
    public record CausalityView(UUID eventId, List<AncestorView> ancestors) {
    }
}
