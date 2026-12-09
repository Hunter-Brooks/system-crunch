package com.lwe.backend.knowledge;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/** Request and response contracts for M05 knowledge (ADR 0005). */
public final class KnowledgeDtos {

    private KnowledgeDtos() {
    }

    /** Canonical truth. confidentiality is public, restricted or secret. */
    public record CreateFactRequest(
            @NotBlank @Size(max = 2000) String proposition,
            UUID subjectEntityId,
            @NotNull Boolean truth,
            @NotBlank String confidentiality) {
    }

    public record FactView(UUID id, String proposition, UUID subjectEntityId, boolean truth, String confidentiality, long revision) {
    }

    /**
     * Information sent from a source to a recipient. claimedTruth is set exactly when factId is set:
     * the sender claims the linked fact is true (true) or false (false).
     */
    public record CreateTransmissionRequest(
            @NotNull UUID sourceEntityId,
            @NotNull UUID recipientEntityId,
            @NotBlank String channel,
            @NotBlank @Size(max = 2000) String proposition,
            UUID factId,
            Boolean claimedTruth,
            @NotNull @Min(0) @Max(100) Integer reliability,
            @NotNull @Min(0) @Max(100) Integer salience,
            @NotBlank String confidentiality,
            @NotNull @Min(0) Long departureMinute,
            @NotNull @Min(0) Long deliveryMinute) {
    }

    public record TransmissionView(UUID id, UUID sourceEntityId, UUID recipientEntityId, String channel,
            String proposition, UUID factId, Boolean claimedTruth, int reliability, int salience,
            String confidentiality, long departureMinute, long deliveryMinute, String status,
            Long deliveredMinute, long revision) {
    }

    /** Delivery and maintenance run through this world minute. It may not exceed the world clock (I12). */
    public record ThroughMinuteRequest(@NotNull @Min(0) Long throughMinute) {
    }

    public record DeliveryResultView(long throughMinute, int delivered, int beliefsCreated,
            int beliefsReinforced, int memoriesCreated) {
    }

    public record MaintenanceResultView(long throughMinute, int memoriesDecayed, int memoriesNowDecayed,
            int summariesCreated, int memoriesConsolidated) {
    }

    public record BeliefView(UUID id, UUID holderEntityId, String proposition, UUID factId, Boolean isTrue,
            int confidence, long acquiredMinute, UUID sourceTransmissionId) {
    }

    public record MemoryView(UUID id, UUID holderEntityId, String summary, int salience, String status,
            String visibility, long atMinute, UUID sourceBeliefId) {
    }

    /** The six directional relationship dimensions, each -100 to 100. */
    public record Dimensions(
            @NotNull @Min(-100) @Max(100) Integer trust,
            @NotNull @Min(-100) @Max(100) Integer affection,
            @NotNull @Min(-100) @Max(100) Integer fear,
            @NotNull @Min(-100) @Max(100) Integer loyalty,
            @NotNull @Min(-100) @Max(100) Integer resentment,
            @NotNull @Min(-100) @Max(100) Integer respect) {
    }

    /** expectedRevision is 0 to create a relationship, otherwise the current revision. */
    public record RelationshipRequest(@NotNull Long expectedRevision, @NotNull @Valid Dimensions values) {
    }

    public record RelationshipView(UUID sourceEntityId, UUID targetEntityId, long revision, Dimensions values) {
    }

    public record RelationshipHistoryView(long revision, long changedMinute, Dimensions values) {
    }
}
