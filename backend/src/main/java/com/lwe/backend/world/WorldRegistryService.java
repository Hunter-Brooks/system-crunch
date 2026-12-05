package com.lwe.backend.world;

import com.lwe.backend.world.WorldDtos.*;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * World registry rules (ADR 0002). Every reference is checked to be a live entity of the expected kind in the same world
 * (I01, AC01) before writing; the composite foreign keys in V2 are the database backstop.
 */
@Service
public class WorldRegistryService {

    private static final Set<String> NPC_TIERS = Set.of("major", "minor");

    private static final RowMapper<WorldView> WORLD_ROW = (rs, n) -> new WorldView(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getLong("world_minute"), rs.getLong("revision"));

    private static final RowMapper<EntityView> ENTITY_ROW = (rs, n) -> new EntityView(
            rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("name"),
            rs.getBoolean("archived"), rs.getLong("revision"));

    private static final RowMapper<SearchHit> HIT_ROW = (rs, n) -> new SearchHit(
            rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("name"));

    private static final RowMapper<LocationView> LOCATION_ROW = (rs, n) -> new LocationView(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getObject("parent_id", UUID.class));

    private static final RowMapper<CharacterView> CHARACTER_ROW = (rs, n) -> new CharacterView(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("role_type"), rs.getString("tier"));

    private static final RowMapper<FactionView> FACTION_ROW = (rs, n) -> new FactionView(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("summary"));

    private static final RowMapper<PopulationView> POPULATION_ROW = (rs, n) -> new PopulationView(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getInt("member_count"),
            rs.getString("culture_name"));

    private static final RowMapper<TerritoryView> TERRITORY_ROW = (rs, n) -> new TerritoryView(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("wkt"));

    private static final RowMapper<RouteView> ROUTE_ROW = (rs, n) -> new RouteView(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getObject("origin_id", UUID.class),
            rs.getObject("destination_id", UUID.class), rs.getInt("duration_minutes"));

    private static final RowMapper<MapAssetView> MAP_ASSET_ROW = (rs, n) -> new MapAssetView(
            rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("asset_ref"),
            rs.getBigDecimal("planar_scale_units_per_pixel"));

    /** World seeds (ADR 0004 Q1) are drawn from a CSPRNG and never changed after creation. */
    private static final SecureRandom SEEDS = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final WorldWriteGuard writeGuard;

    public WorldRegistryService(JdbcTemplate jdbc, WorldWriteGuard writeGuard) {
        this.jdbc = jdbc;
        this.writeGuard = writeGuard;
    }

    // ---------------------------------------------------------------- worlds

    @Transactional
    public WorldView createWorld(String name) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO worlds (id, name, world_seed) VALUES (?, ?, ?)", id, name, SEEDS.nextLong());
        jdbc.update("INSERT INTO world_settings (world_id) VALUES (?)", id);
        return findWorld(id);
    }

    @Transactional(readOnly = true)
    public List<WorldView> listWorlds() {
        return jdbc.query("SELECT id, name, world_minute, revision FROM worlds ORDER BY name, id", WORLD_ROW);
    }

    @Transactional(readOnly = true)
    public WorldView findWorld(UUID worldId) {
        return jdbc.query("SELECT id, name, world_minute, revision FROM worlds WHERE id = ?", WORLD_ROW, worldId)
                .stream().findFirst()
                .orElseThrow(() -> WorldRuleException.notFound("World not found"));
    }

    // ------------------------------------------------- entities, aliases, search

    @Transactional(readOnly = true)
    public List<SearchHit> search(UUID worldId, String query) {
        requireWorld(worldId);
        if (query == null || query.isBlank()) {
            throw WorldRuleException.badRequest("Search query must not be blank");
        }
        String pattern = "%" + escapeLike(query.trim()) + "%";
        return jdbc.query("""
                SELECT DISTINCT e.id, e.kind, e.name
                FROM entities e
                LEFT JOIN entity_aliases a ON a.world_id = e.world_id AND a.entity_id = e.id
                WHERE e.world_id = ? AND NOT e.archived
                  AND (e.name ILIKE ? ESCAPE '\\' OR a.alias ILIKE ? ESCAPE '\\')
                ORDER BY e.name, e.id
                LIMIT 100
                """, HIT_ROW, worldId, pattern, pattern);
    }

    /** Escapes LIKE wildcards so user input matches literally. */
    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    @Transactional
    public void addAlias(UUID worldId, UUID entityId, AliasRequest req) {
        requireWritable(worldId);
        liveKind(worldId, entityId);
        jdbc.update("INSERT INTO entity_aliases (id, world_id, entity_id, alias) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), worldId, entityId, req.alias());
    }

    /** Archives rather than deletes (I17). Requires the caller to hold the current revision. */
    @Transactional
    public EntityView archiveEntity(UUID worldId, UUID entityId, long expectedRevision) {
        requireWritable(worldId);
        int updated = jdbc.update("""
                UPDATE entities SET archived = true, revision = revision + 1, updated_at = now()
                WHERE world_id = ? AND id = ? AND revision = ? AND NOT archived
                """, worldId, entityId, expectedRevision);
        if (updated == 0) {
            List<EntityView> current = jdbc.query(
                    "SELECT id, kind, name, archived, revision FROM entities WHERE world_id = ? AND id = ?",
                    ENTITY_ROW, worldId, entityId);
            if (current.isEmpty()) {
                throw WorldRuleException.notFound("Entity not found in this world");
            }
            throw WorldRuleException.conflict("Revision mismatch or entity already archived");
        }
        return jdbc.query("SELECT id, kind, name, archived, revision FROM entities WHERE world_id = ? AND id = ?",
                ENTITY_ROW, worldId, entityId).get(0);
    }

    // ---------------------------------------------------------------- locations

    @Transactional
    public LocationView createLocation(UUID worldId, LocationRequest req) {
        requireWritable(worldId);
        if (req.parentId() != null) {
            requireLiveKind(worldId, req.parentId(), "location");
        }
        UUID id = insertEntity(worldId, "location", req.name());
        jdbc.update("INSERT INTO locations (id, world_id, parent_id) VALUES (?, ?, ?)", id, worldId, req.parentId());
        return new LocationView(id, req.name(), req.parentId());
    }

    @Transactional(readOnly = true)
    public List<LocationView> listLocations(UUID worldId) {
        requireWorld(worldId);
        return jdbc.query("""
                SELECT e.id, e.name, l.parent_id
                FROM locations l
                JOIN entities e ON e.world_id = l.world_id AND e.id = l.id
                WHERE l.world_id = ? AND NOT e.archived
                ORDER BY e.name, e.id
                """, LOCATION_ROW, worldId);
    }

    // ---------------------------------------------------------------- characters

    @Transactional
    public CharacterView createCharacter(UUID worldId, CharacterRequest req) {
        requireWritable(worldId);
        String role = req.roleType();
        String tier = req.tier();
        if ("npc".equals(role)) {
            if (tier == null || !NPC_TIERS.contains(tier)) {
                throw WorldRuleException.badRequest("NPC requires tier major or minor");
            }
        } else if ("pc".equals(role)) {
            if (tier != null) {
                throw WorldRuleException.badRequest("PC cannot carry an NPC tier");
            }
        } else {
            throw WorldRuleException.badRequest("roleType must be npc or pc");
        }
        UUID id = insertEntity(worldId, "character", req.name());
        jdbc.update("INSERT INTO characters (id, world_id, role_type) VALUES (?, ?, ?)", id, worldId, role);
        if ("npc".equals(role)) {
            jdbc.update("INSERT INTO npc_profiles (character_id, world_id, tier) VALUES (?, ?, ?)", id, worldId, tier);
            return new CharacterView(id, req.name(), role, tier);
        }
        jdbc.update("INSERT INTO player_profiles (character_id, world_id) VALUES (?, ?)", id, worldId);
        return new CharacterView(id, req.name(), role, null);
    }

    @Transactional(readOnly = true)
    public List<CharacterView> listCharacters(UUID worldId) {
        requireWorld(worldId);
        return jdbc.query("""
                SELECT e.id, e.name, c.role_type, np.tier
                FROM characters c
                JOIN entities e ON e.world_id = c.world_id AND e.id = c.id
                LEFT JOIN npc_profiles np ON np.world_id = c.world_id AND np.character_id = c.id
                WHERE c.world_id = ? AND NOT e.archived
                ORDER BY e.name, e.id
                """, CHARACTER_ROW, worldId);
    }

    // ---------------------------------------------------------------- factions

    @Transactional
    public FactionView createFaction(UUID worldId, FactionRequest req) {
        requireWritable(worldId);
        UUID id = insertEntity(worldId, "faction", req.name());
        jdbc.update("INSERT INTO factions (id, world_id, summary) VALUES (?, ?, ?)", id, worldId, req.summary());
        return new FactionView(id, req.name(), req.summary());
    }

    @Transactional(readOnly = true)
    public List<FactionView> listFactions(UUID worldId) {
        requireWorld(worldId);
        return jdbc.query("""
                SELECT e.id, e.name, f.summary
                FROM factions f
                JOIN entities e ON e.world_id = f.world_id AND e.id = f.id
                WHERE f.world_id = ? AND NOT e.archived
                ORDER BY e.name, e.id
                """, FACTION_ROW, worldId);
    }

    @Transactional
    public FactionRoleView createFactionRole(UUID worldId, UUID factionId, FactionRoleRequest req) {
        requireWritable(worldId);
        requireLiveKind(worldId, factionId, "faction");
        if (req.authorityLevel() < 0) {
            throw WorldRuleException.badRequest("Authority level must be zero or greater");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO faction_roles (id, world_id, faction_id, name, authority_level) VALUES (?, ?, ?, ?, ?)",
                id, worldId, factionId, req.name(), req.authorityLevel());
        return new FactionRoleView(id, factionId, req.name(), req.authorityLevel());
    }

    @Transactional
    public MembershipView addMembership(UUID worldId, UUID factionId, MembershipRequest req) {
        requireWritable(worldId);
        requireLiveKind(worldId, factionId, "faction");
        requireLiveKind(worldId, req.characterId(), "character");
        if (req.roleId() != null) {
            Integer roles = jdbc.queryForObject(
                    "SELECT count(*) FROM faction_roles WHERE world_id = ? AND faction_id = ? AND id = ?",
                    Integer.class, worldId, factionId, req.roleId());
            if (roles == null || roles == 0) {
                throw WorldRuleException.unprocessable("Role does not belong to this faction in this world");
            }
        }
        jdbc.update("INSERT INTO faction_memberships (world_id, faction_id, character_id, role_id) VALUES (?, ?, ?, ?)",
                worldId, factionId, req.characterId(), req.roleId());
        return new MembershipView(factionId, req.characterId(), req.roleId());
    }

    // ---------------------------------------------------------------- population

    @Transactional
    public PopulationView createPopulationGroup(UUID worldId, PopulationRequest req) {
        requireWritable(worldId);
        if (req.memberCount() < 0) {
            throw WorldRuleException.badRequest("Member count must be zero or greater");
        }
        UUID id = insertEntity(worldId, "population_group", req.name());
        jdbc.update("INSERT INTO population_groups (id, world_id, member_count, culture_name) VALUES (?, ?, ?, ?)",
                id, worldId, req.memberCount(), req.cultureName());
        return new PopulationView(id, req.name(), req.memberCount(), req.cultureName());
    }

    @Transactional(readOnly = true)
    public List<PopulationView> listPopulationGroups(UUID worldId) {
        requireWorld(worldId);
        return jdbc.query("""
                SELECT e.id, e.name, p.member_count, p.culture_name
                FROM population_groups p
                JOIN entities e ON e.world_id = p.world_id AND e.id = p.id
                WHERE p.world_id = ? AND NOT e.archived
                ORDER BY e.name, e.id
                """, POPULATION_ROW, worldId);
    }

    // ---------------------------------------------------------------- territories

    @Transactional
    public TerritoryView createTerritory(UUID worldId, TerritoryRequest req) {
        requireWritable(worldId);
        String wkt = req.boundaryWkt();
        if (wkt != null && !isValidPolygon(wkt)) {
            throw WorldRuleException.badRequest("Boundary must be a valid planar POLYGON in WKT");
        }
        UUID id = insertEntity(worldId, "territory", req.name());
        jdbc.update("INSERT INTO territories (id, world_id, boundary) VALUES (?, ?, ST_GeomFromText(?, 0))",
                id, worldId, wkt);
        return new TerritoryView(id, req.name(), wkt);
    }

    @Transactional(readOnly = true)
    public List<TerritoryView> listTerritories(UUID worldId) {
        requireWorld(worldId);
        return jdbc.query("""
                SELECT e.id, e.name, ST_AsText(t.boundary) AS wkt
                FROM territories t
                JOIN entities e ON e.world_id = t.world_id AND e.id = t.id
                WHERE t.world_id = ? AND NOT e.archived
                ORDER BY e.name, e.id
                """, TERRITORY_ROW, worldId);
    }

    /** Claimant must be a live faction or population group in the same world; its kind is read from the registry. */
    @Transactional
    public ClaimView addClaim(UUID worldId, UUID territoryId, ClaimRequest req) {
        requireWritable(worldId);
        requireLiveKind(worldId, territoryId, "territory");
        String kind = liveKind(worldId, req.claimantId());
        if (!"faction".equals(kind) && !"population_group".equals(kind)) {
            throw WorldRuleException.unprocessable("Only a faction or population group can claim territory");
        }
        jdbc.update("""
                INSERT INTO territory_claims (world_id, territory_id, claimant_id, claimant_kind, since_minute)
                VALUES (?, ?, ?, ?, ?)
                """, worldId, territoryId, req.claimantId(), kind, req.sinceMinute());
        return new ClaimView(territoryId, req.claimantId(), kind, req.sinceMinute());
    }

    private boolean isValidPolygon(String wkt) {
        try {
            Boolean valid = jdbc.queryForObject(
                    "SELECT ST_IsValid(g) AND ST_GeometryType(g) = 'ST_Polygon' "
                            + "FROM (SELECT ST_GeomFromText(?, 0) AS g) s",
                    Boolean.class, wkt);
            return Boolean.TRUE.equals(valid);
        } catch (DataAccessException ex) {
            return false;
        }
    }

    // ---------------------------------------------------------------- routes

    @Transactional
    public RouteView createRoute(UUID worldId, RouteRequest req) {
        requireWritable(worldId);
        if (req.durationMinutes() < 1) {
            throw WorldRuleException.badRequest("Route duration must be at least one minute");
        }
        if (req.originId().equals(req.destinationId())) {
            throw WorldRuleException.unprocessable("Route endpoints must differ");
        }
        requireLiveKind(worldId, req.originId(), "location");
        requireLiveKind(worldId, req.destinationId(), "location");
        UUID id = insertEntity(worldId, "route", req.name());
        jdbc.update("""
                INSERT INTO routes (id, world_id, origin_id, destination_id, duration_minutes)
                VALUES (?, ?, ?, ?, ?)
                """, id, worldId, req.originId(), req.destinationId(), req.durationMinutes());
        return new RouteView(id, req.name(), req.originId(), req.destinationId(), req.durationMinutes());
    }

    @Transactional(readOnly = true)
    public List<RouteView> listRoutes(UUID worldId) {
        requireWorld(worldId);
        return jdbc.query("""
                SELECT e.id, e.name, r.origin_id, r.destination_id, r.duration_minutes
                FROM routes r
                JOIN entities e ON e.world_id = r.world_id AND e.id = r.id
                WHERE r.world_id = ? AND NOT e.archived
                ORDER BY e.name, e.id
                """, ROUTE_ROW, worldId);
    }

    // ---------------------------------------------------------------- map assets

    @Transactional
    public MapAssetView createMapAsset(UUID worldId, MapAssetRequest req) {
        requireWritable(worldId);
        BigDecimal scale = req.planarScaleUnitsPerPixel();
        if (scale != null && scale.signum() <= 0) {
            throw WorldRuleException.badRequest("Planar scale must be greater than zero");
        }
        UUID id = insertEntity(worldId, "map_asset", req.name());
        jdbc.update("""
                INSERT INTO map_assets (id, world_id, asset_ref, planar_scale_units_per_pixel)
                VALUES (?, ?, ?, ?)
                """, id, worldId, req.assetRef(), scale);
        return new MapAssetView(id, req.name(), req.assetRef(), scale);
    }

    @Transactional(readOnly = true)
    public List<MapAssetView> listMapAssets(UUID worldId) {
        requireWorld(worldId);
        return jdbc.query("""
                SELECT e.id, e.name, m.asset_ref, m.planar_scale_units_per_pixel
                FROM map_assets m
                JOIN entities e ON e.world_id = m.world_id AND e.id = m.id
                WHERE m.world_id = ? AND NOT e.archived
                ORDER BY e.name, e.id
                """, MAP_ASSET_ROW, worldId);
    }

    // ---------------------------------------------------------------- shared helpers

    private void requireWorld(UUID worldId) {
        findWorld(worldId);
    }

    /** Ordinary edits: the world must exist and no scheduler run may be active (ADR 0004 Q4, AC07). */
    private void requireWritable(UUID worldId) {
        findWorld(worldId);
        writeGuard.requireOrdinaryWriteAllowed(worldId);
    }

    private UUID insertEntity(UUID worldId, String kind, String name) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO entities (id, world_id, kind, name) VALUES (?, ?, ?, ?)", id, worldId, kind, name);
        return id;
    }

    /** Returns the kind of a non-archived entity in this world, or rejects a reference from another world or an archived one. */
    private String liveKind(UUID worldId, UUID entityId) {
        List<String> kinds = jdbc.query(
                "SELECT kind FROM entities WHERE world_id = ? AND id = ? AND NOT archived",
                (rs, n) -> rs.getString("kind"), worldId, entityId);
        if (kinds.isEmpty()) {
            throw WorldRuleException.unprocessable("Referenced entity is not a live entity in this world");
        }
        return kinds.get(0);
    }

    private void requireLiveKind(UUID worldId, UUID entityId, String kind) {
        if (!kind.equals(liveKind(worldId, entityId))) {
            throw WorldRuleException.unprocessable("Referenced entity must be a live " + kind + " in this world");
        }
    }
}
