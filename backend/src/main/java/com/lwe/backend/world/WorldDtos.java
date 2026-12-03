package com.lwe.backend.world;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;

/** Request and response contracts for world management (ADR 0002). */
public final class WorldDtos {

    private WorldDtos() {
    }

    public record CreateWorldRequest(@NotBlank @Size(max = 120) String name) {
    }

    public record WorldView(UUID id, String name, long worldMinute, long revision) {
    }

    public record EntityView(UUID id, String kind, String name, boolean archived, long revision) {
    }

    public record SearchHit(UUID id, String kind, String name) {
    }

    public record AliasRequest(@NotBlank @Size(max = 200) String alias) {
    }

    public record ArchiveRequest(@NotNull Long expectedRevision) {
    }

    public record LocationRequest(@NotBlank @Size(max = 200) String name, UUID parentId) {
    }

    public record LocationView(UUID id, String name, UUID parentId) {
    }

    /** roleType is "npc" or "pc"; tier ("major" or "minor") is required for npc and forbidden for pc. */
    public record CharacterRequest(@NotBlank @Size(max = 200) String name, @NotBlank String roleType, String tier) {
    }

    public record CharacterView(UUID id, String name, String roleType, String tier) {
    }

    public record FactionRequest(@NotBlank @Size(max = 200) String name, @Size(max = 2000) String summary) {
    }

    public record FactionView(UUID id, String name, String summary) {
    }

    public record FactionRoleRequest(@NotBlank @Size(max = 120) String name, @Min(0) int authorityLevel) {
    }

    public record FactionRoleView(UUID id, UUID factionId, String name, int authorityLevel) {
    }

    public record MembershipRequest(@NotNull UUID characterId, UUID roleId) {
    }

    public record MembershipView(UUID factionId, UUID characterId, UUID roleId) {
    }

    public record PopulationRequest(@NotBlank @Size(max = 200) String name, @Min(0) int memberCount,
            @Size(max = 120) String cultureName) {
    }

    public record PopulationView(UUID id, String name, int memberCount, String cultureName) {
    }

    /** boundaryWkt is an optional planar POLYGON in WKT (SRID 0). */
    public record TerritoryRequest(@NotBlank @Size(max = 200) String name, String boundaryWkt) {
    }

    public record TerritoryView(UUID id, String name, String boundaryWkt) {
    }

    public record ClaimRequest(@NotNull UUID claimantId, Long sinceMinute) {
    }

    public record ClaimView(UUID territoryId, UUID claimantId, String claimantKind, Long sinceMinute) {
    }

    public record RouteRequest(@NotBlank @Size(max = 200) String name, @NotNull UUID originId,
            @NotNull UUID destinationId, @Min(1) int durationMinutes) {
    }

    public record RouteView(UUID id, String name, UUID originId, UUID destinationId, int durationMinutes) {
    }

    public record MapAssetRequest(@NotBlank @Size(max = 200) String name, @NotBlank @Size(max = 500) String assetRef,
            BigDecimal planarScaleUnitsPerPixel) {
    }

    public record MapAssetView(UUID id, String name, String assetRef, BigDecimal planarScaleUnitsPerPixel) {
    }
}
