package com.lwe.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lwe.backend.world.WorldDtos.AliasRequest;
import com.lwe.backend.world.WorldDtos.CharacterRequest;
import com.lwe.backend.world.WorldDtos.CharacterView;
import com.lwe.backend.world.WorldDtos.ClaimRequest;
import com.lwe.backend.world.WorldDtos.EntityView;
import com.lwe.backend.world.WorldDtos.FactionRequest;
import com.lwe.backend.world.WorldDtos.FactionRoleRequest;
import com.lwe.backend.world.WorldDtos.FactionView;
import com.lwe.backend.world.WorldDtos.LocationRequest;
import com.lwe.backend.world.WorldDtos.LocationView;
import com.lwe.backend.world.WorldDtos.MapAssetRequest;
import com.lwe.backend.world.WorldDtos.MembershipRequest;
import com.lwe.backend.world.WorldDtos.PopulationRequest;
import com.lwe.backend.world.WorldDtos.RouteRequest;
import com.lwe.backend.world.WorldDtos.RouteView;
import com.lwe.backend.world.WorldDtos.SearchHit;
import com.lwe.backend.world.WorldDtos.TerritoryRequest;
import com.lwe.backend.world.WorldDtos.TerritoryView;
import com.lwe.backend.world.WorldDtos.WorldView;
import com.lwe.backend.world.WorldRegistryService;
import com.lwe.backend.world.WorldRuleException;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * M02 world management tests (ADR 0002). Positive and negative cases for AC01 (cross-world references rejected),
 * the PC/NPC schema invariant, search, archive semantics, population and territory rules.
 * Each test creates its own worlds, so tests do not depend on each other.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class WorldRegistryTest {

    @Autowired
    private WorldRegistryService registry;

    @Autowired
    private JdbcTemplate jdbc;

    private WorldView world(String name) {
        return registry.createWorld(name);
    }

    private LocationView location(UUID worldId, String name) {
        return registry.createLocation(worldId, new LocationRequest(name, null));
    }

    private static void assertRule(ThrowingCallable call, HttpStatus status) {
        assertThatThrownBy(call).isInstanceOfSatisfying(WorldRuleException.class,
                ex -> assertThat(ex.status()).isEqualTo(status));
    }

    // ---- worlds

    @Test
    void createWorldStoresDefaultCalendarSettings() {
        WorldView w = world("Aster");

        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM world_settings WHERE world_id = ? AND minutes_per_day = 1440", Integer.class, w.id());
        assertThat(rows).isEqualTo(1);
    }

    // ---- AC01 world isolation

    @Test
    void crossWorldRouteEndpointIsRejectedByService() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        LocationView aGate = location(a.id(), "Gate");
        LocationView bKeep = location(b.id(), "Keep");

        assertRule(() -> registry.createRoute(b.id(), new RouteRequest("Road", aGate.id(), bKeep.id(), 30)),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void crossWorldRouteIsRejectedByDatabaseConstraintBackstop() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        LocationView aGate = location(a.id(), "Gate");
        LocationView bKeep = location(b.id(), "Keep");
        UUID routeId = UUID.randomUUID();
        jdbc.update("INSERT INTO entities (id, world_id, kind, name) VALUES (?, ?, 'route', 'Sneaky')", routeId, b.id());

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO routes (id, world_id, origin_id, destination_id, duration_minutes) VALUES (?, ?, ?, ?, 5)",
                routeId, b.id(), aGate.id(), bKeep.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void crossWorldClaimantIsRejected() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        TerritoryView marsh = registry.createTerritory(a.id(), new TerritoryRequest("Marsh", null));
        FactionView foreign = registry.createFaction(b.id(), new FactionRequest("Ember Pact", null));

        assertRule(() -> registry.addClaim(a.id(), marsh.id(), new ClaimRequest(foreign.id(), null)),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void listingsOnlyReturnTheirOwnWorld() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        location(a.id(), "Only In A");

        List<LocationView> inB = registry.listLocations(b.id());
        assertThat(inB).noneMatch(loc -> loc.name().equals("Only In A"));
    }

    @Test
    void crossWorldMembershipIsRejectedByService() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        FactionView guildA = registry.createFaction(a.id(), new FactionRequest("Guild", null));
        CharacterView maraB = registry.createCharacter(b.id(), new CharacterRequest("Mara", "npc", "minor"));

        assertRule(() -> registry.addMembership(a.id(), guildA.id(), new MembershipRequest(maraB.id(), null)),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void crossWorldMembershipIsRejectedByDatabaseConstraintBackstop() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        FactionView guildA = registry.createFaction(a.id(), new FactionRequest("Guild", null));
        CharacterView maraB = registry.createCharacter(b.id(), new CharacterRequest("Mara", "npc", "minor"));

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO faction_memberships (world_id, faction_id, character_id) VALUES (?, ?, ?)",
                a.id(), guildA.id(), maraB.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void crossWorldFactionRoleOwnerIsRejected() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        FactionView guildB = registry.createFaction(b.id(), new FactionRequest("Guild", null));

        assertRule(() -> registry.createFactionRole(a.id(), guildB.id(), new FactionRoleRequest("Master", 3)),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void crossWorldAliasIsRejected() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        LocationView keepB = location(b.id(), "Keep");

        assertRule(() -> registry.addAlias(a.id(), keepB.id(), new AliasRequest("Castle")),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void crossWorldArchiveIsNotFound() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        LocationView keepB = location(b.id(), "Keep");

        assertRule(() -> registry.archiveEntity(a.id(), keepB.id(), 0), HttpStatus.NOT_FOUND);
    }

    // ---- locations

    @Test
    void locationParentMustBeLiveLocationInSameWorld() {
        WorldView a = world("World A");
        WorldView b = world("World B");
        LocationView parentInA = location(a.id(), "Capital");

        assertRule(() -> registry.createLocation(b.id(), new LocationRequest("Suburb", parentInA.id())),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void locationSelfParentIsRejectedByDatabaseCheck() {
        LocationView loc = location(world("Cycle").id(), "Loop");

        assertThatThrownBy(() -> jdbc.update("UPDATE locations SET parent_id = id WHERE id = ?", loc.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void routeEndpointsMustDiffer() {
        WorldView w = world("Routes");
        LocationView gate = location(w.id(), "Gate");

        assertRule(() -> registry.createRoute(w.id(), new RouteRequest("Loop", gate.id(), gate.id(), 10)),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void routeWithinWorldIsStoredWithDuration() {
        WorldView w = world("Routes");
        LocationView gate = location(w.id(), "Gate");
        LocationView keep = location(w.id(), "Keep");

        RouteView route = registry.createRoute(w.id(), new RouteRequest("Causeway", gate.id(), keep.id(), 45));

        assertThat(route.durationMinutes()).isEqualTo(45);
        assertThat(registry.listRoutes(w.id())).extracting(RouteView::id).contains(route.id());
    }

    // ---- characters: PC is never an agent (I04), NPC carries a tier

    @Test
    void npcRequiresTierAndPcRejectsTier() {
        WorldView w = world("Cast");

        assertRule(() -> registry.createCharacter(w.id(), new CharacterRequest("Mara", "npc", null)),
                HttpStatus.BAD_REQUEST);
        assertRule(() -> registry.createCharacter(w.id(), new CharacterRequest("Osric", "pc", "major")),
                HttpStatus.BAD_REQUEST);
    }

    @Test
    void playerCharacterHasOnlyPlayerProfile() {
        WorldView w = world("Cast");
        CharacterView pc = registry.createCharacter(w.id(), new CharacterRequest("Lys", "pc", null));

        Integer npcRows = jdbc.queryForObject(
                "SELECT count(*) FROM npc_profiles WHERE character_id = ?", Integer.class, pc.id());
        Integer pcRows = jdbc.queryForObject(
                "SELECT count(*) FROM player_profiles WHERE character_id = ?", Integer.class, pc.id());
        assertThat(npcRows).isZero();
        assertThat(pcRows).isEqualTo(1);
    }

    @Test
    void npcProfileCannotAttachToPlayerCharacter() {
        WorldView w = world("Cast");
        CharacterView pc = registry.createCharacter(w.id(), new CharacterRequest("Lys", "pc", null));

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO npc_profiles (character_id, world_id, tier) VALUES (?, ?, 'major')", pc.id(), w.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void npcCreatedWithTier() {
        WorldView w = world("Cast");
        CharacterView npc = registry.createCharacter(w.id(), new CharacterRequest("Mara", "npc", "minor"));

        assertThat(npc.tier()).isEqualTo("minor");
        assertThat(registry.listCharacters(w.id())).anyMatch(c -> c.id().equals(npc.id()) && "minor".equals(c.tier()));
    }

    // ---- factions

    @Test
    void membershipRoleMustBelongToSameFaction() {
        WorldView w = world("Factions");
        FactionView guild = registry.createFaction(w.id(), new FactionRequest("Guild", null));
        FactionView cult = registry.createFaction(w.id(), new FactionRequest("Cult", null));
        var guildRole = registry.createFactionRole(w.id(), guild.id(), new FactionRoleRequest("Master", 5));
        CharacterView npc = registry.createCharacter(w.id(), new CharacterRequest("Mara", "npc", "major"));

        assertRule(() -> registry.addMembership(w.id(), cult.id(),
                new MembershipRequest(npc.id(), guildRole.id())), HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void negativeAuthorityLevelIsRejected() {
        WorldView w = world("Factions");
        FactionView guild = registry.createFaction(w.id(), new FactionRequest("Guild", null));

        assertRule(() -> registry.createFactionRole(w.id(), guild.id(), new FactionRoleRequest("Bad", -1)),
                HttpStatus.BAD_REQUEST);
    }

    // ---- population

    @Test
    void negativePopulationCountIsRejected() {
        WorldView w = world("Population");

        assertRule(() -> registry.createPopulationGroup(w.id(), new PopulationRequest("Refugees", -3, null)),
                HttpStatus.BAD_REQUEST);
    }

    @Test
    void claimantMustBeFactionOrPopulationGroup() {
        WorldView w = world("Claims");
        TerritoryView plain = registry.createTerritory(w.id(), new TerritoryRequest("Plain", null));
        CharacterView npc = registry.createCharacter(w.id(), new CharacterRequest("Mara", "npc", "minor"));

        assertRule(() -> registry.addClaim(w.id(), plain.id(), new ClaimRequest(npc.id(), null)),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    // ---- territories

    @Test
    void validPlanarPolygonIsAccepted() {
        WorldView w = world("Maps");

        TerritoryView t = registry.createTerritory(w.id(),
                new TerritoryRequest("Square", "POLYGON((0 0, 10 0, 10 10, 0 10, 0 0))"));

        assertThat(registry.listTerritories(w.id())).anyMatch(x -> x.id().equals(t.id()) && x.boundaryWkt() != null);
    }

    @Test
    void selfIntersectingPolygonAndLineAreRejected() {
        WorldView w = world("Maps");

        assertRule(() -> registry.createTerritory(w.id(),
                new TerritoryRequest("Bowtie", "POLYGON((0 0, 10 10, 10 0, 0 10, 0 0))")), HttpStatus.BAD_REQUEST);
        assertRule(() -> registry.createTerritory(w.id(),
                new TerritoryRequest("Line", "LINESTRING(0 0, 1 1)")), HttpStatus.BAD_REQUEST);
    }

    // ---- search (ILIKE with escaped wildcards) and archive (I17)

    @Test
    void searchMatchesUnderscoreLiterally() {
        WorldView w = world("Search");
        location(w.id(), "Grey_Ash");
        location(w.id(), "GreyXAsh");

        List<SearchHit> hits = registry.search(w.id(), "y_A");

        assertThat(hits).extracting(SearchHit::name).containsExactly("Grey_Ash");
    }

    @Test
    void searchTreatsPercentLiterally() {
        WorldView w = world("Search");
        location(w.id(), "Ashwick");

        assertThat(registry.search(w.id(), "%")).isEmpty();
    }

    @Test
    void searchFindsAliasesAndSkipsArchived() {
        WorldView w = world("Search");
        LocationView ashwick = location(w.id(), "Ashwick");
        location(w.id(), "Ashford");
        registry.addAlias(w.id(), ashwick.id(), new AliasRequest("Lantern Vale"));

        assertThat(registry.search(w.id(), "lantern")).extracting(SearchHit::name).containsExactly("Ashwick");

        registry.archiveEntity(w.id(), ashwick.id(), 0);
        assertThat(registry.search(w.id(), "Ash")).extracting(SearchHit::name).containsExactly("Ashford");
    }

    @Test
    void blankSearchIsRejected() {
        WorldView w = world("Search");

        assertRule(() -> registry.search(w.id(), "   "), HttpStatus.BAD_REQUEST);
    }

    @Test
    void archiveRequiresCurrentRevisionAndIsNotRepeatable() {
        WorldView w = world("Archive");
        LocationView loc = location(w.id(), "Old Mill");

        assertRule(() -> registry.archiveEntity(w.id(), loc.id(), 7), HttpStatus.CONFLICT);

        EntityView archived = registry.archiveEntity(w.id(), loc.id(), 0);
        assertThat(archived.archived()).isTrue();
        assertThat(archived.revision()).isEqualTo(1L);

        assertRule(() -> registry.archiveEntity(w.id(), loc.id(), 1), HttpStatus.CONFLICT);
    }

    @Test
    void archivedReferenceCannotBeUsedForNewRelations() {
        WorldView w = world("Archive");
        LocationView gate = location(w.id(), "Gate");
        LocationView keep = location(w.id(), "Keep");
        registry.archiveEntity(w.id(), gate.id(), 0);

        assertRule(() -> registry.createRoute(w.id(), new RouteRequest("Road", gate.id(), keep.id(), 20)),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void mapAssetScaleMustBePositive() {
        WorldView w = world("Maps");

        assertRule(() -> registry.createMapAsset(w.id(),
                new MapAssetRequest("Atlas", "maps/atlas.png", BigDecimal.ZERO)), HttpStatus.BAD_REQUEST);
    }
}
