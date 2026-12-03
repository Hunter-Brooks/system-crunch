package com.lwe.backend.world;

import com.lwe.backend.world.WorldDtos.*;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** World management endpoints under /api/v1 (ADR 0002 decision 4). */
@RestController
@RequestMapping("/api/v1/worlds")
public class WorldRegistryController {

    private final WorldRegistryService service;

    public WorldRegistryController(WorldRegistryService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public WorldView createWorld(@Valid @RequestBody CreateWorldRequest req) {
        return service.createWorld(req.name());
    }

    @GetMapping
    public List<WorldView> listWorlds() {
        return service.listWorlds();
    }

    @GetMapping("/{worldId}")
    public WorldView getWorld(@PathVariable UUID worldId) {
        return service.findWorld(worldId);
    }

    @GetMapping("/{worldId}/entities/search")
    public List<SearchHit> search(@PathVariable UUID worldId, @RequestParam(required = false) String q) {
        return service.search(worldId, q);
    }

    @PostMapping("/{worldId}/entities/{entityId}/aliases")
    @ResponseStatus(HttpStatus.CREATED)
    public void addAlias(@PathVariable UUID worldId, @PathVariable UUID entityId, @Valid @RequestBody AliasRequest req) {
        service.addAlias(worldId, entityId, req);
    }

    @PostMapping("/{worldId}/entities/{entityId}/archive")
    public EntityView archive(@PathVariable UUID worldId, @PathVariable UUID entityId,
            @Valid @RequestBody ArchiveRequest req) {
        return service.archiveEntity(worldId, entityId, req.expectedRevision());
    }

    @PostMapping("/{worldId}/locations")
    @ResponseStatus(HttpStatus.CREATED)
    public LocationView createLocation(@PathVariable UUID worldId, @Valid @RequestBody LocationRequest req) {
        return service.createLocation(worldId, req);
    }

    @GetMapping("/{worldId}/locations")
    public List<LocationView> listLocations(@PathVariable UUID worldId) {
        return service.listLocations(worldId);
    }

    @PostMapping("/{worldId}/characters")
    @ResponseStatus(HttpStatus.CREATED)
    public CharacterView createCharacter(@PathVariable UUID worldId, @Valid @RequestBody CharacterRequest req) {
        return service.createCharacter(worldId, req);
    }

    @GetMapping("/{worldId}/characters")
    public List<CharacterView> listCharacters(@PathVariable UUID worldId) {
        return service.listCharacters(worldId);
    }

    @PostMapping("/{worldId}/factions")
    @ResponseStatus(HttpStatus.CREATED)
    public FactionView createFaction(@PathVariable UUID worldId, @Valid @RequestBody FactionRequest req) {
        return service.createFaction(worldId, req);
    }

    @GetMapping("/{worldId}/factions")
    public List<FactionView> listFactions(@PathVariable UUID worldId) {
        return service.listFactions(worldId);
    }

    @PostMapping("/{worldId}/factions/{factionId}/roles")
    @ResponseStatus(HttpStatus.CREATED)
    public FactionRoleView createFactionRole(@PathVariable UUID worldId, @PathVariable UUID factionId,
            @Valid @RequestBody FactionRoleRequest req) {
        return service.createFactionRole(worldId, factionId, req);
    }

    @PostMapping("/{worldId}/factions/{factionId}/memberships")
    @ResponseStatus(HttpStatus.CREATED)
    public MembershipView addMembership(@PathVariable UUID worldId, @PathVariable UUID factionId,
            @Valid @RequestBody MembershipRequest req) {
        return service.addMembership(worldId, factionId, req);
    }

    @PostMapping("/{worldId}/population-groups")
    @ResponseStatus(HttpStatus.CREATED)
    public PopulationView createPopulationGroup(@PathVariable UUID worldId, @Valid @RequestBody PopulationRequest req) {
        return service.createPopulationGroup(worldId, req);
    }

    @GetMapping("/{worldId}/population-groups")
    public List<PopulationView> listPopulationGroups(@PathVariable UUID worldId) {
        return service.listPopulationGroups(worldId);
    }

    @PostMapping("/{worldId}/territories")
    @ResponseStatus(HttpStatus.CREATED)
    public TerritoryView createTerritory(@PathVariable UUID worldId, @Valid @RequestBody TerritoryRequest req) {
        return service.createTerritory(worldId, req);
    }

    @GetMapping("/{worldId}/territories")
    public List<TerritoryView> listTerritories(@PathVariable UUID worldId) {
        return service.listTerritories(worldId);
    }

    @PostMapping("/{worldId}/territories/{territoryId}/claims")
    @ResponseStatus(HttpStatus.CREATED)
    public ClaimView addClaim(@PathVariable UUID worldId, @PathVariable UUID territoryId,
            @Valid @RequestBody ClaimRequest req) {
        return service.addClaim(worldId, territoryId, req);
    }

    @PostMapping("/{worldId}/routes")
    @ResponseStatus(HttpStatus.CREATED)
    public RouteView createRoute(@PathVariable UUID worldId, @Valid @RequestBody RouteRequest req) {
        return service.createRoute(worldId, req);
    }

    @GetMapping("/{worldId}/routes")
    public List<RouteView> listRoutes(@PathVariable UUID worldId) {
        return service.listRoutes(worldId);
    }

    @PostMapping("/{worldId}/map-assets")
    @ResponseStatus(HttpStatus.CREATED)
    public MapAssetView createMapAsset(@PathVariable UUID worldId, @Valid @RequestBody MapAssetRequest req) {
        return service.createMapAsset(worldId, req);
    }

    @GetMapping("/{worldId}/map-assets")
    public List<MapAssetView> listMapAssets(@PathVariable UUID worldId) {
        return service.listMapAssets(worldId);
    }
}
