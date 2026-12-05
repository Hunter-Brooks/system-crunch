package com.lwe.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.lwe.backend.events.EventDtos.AncestorView;
import com.lwe.backend.events.EventDtos.CreateEventRequest;
import com.lwe.backend.events.EventDtos.CreatedEventView;
import com.lwe.backend.events.EventDtos.EffectRequest;
import com.lwe.backend.events.EventDtos.EventView;
import com.lwe.backend.events.EventDtos.ParticipantRequest;
import com.lwe.backend.events.EventLedgerService;
import com.lwe.backend.world.WorldDtos.CharacterRequest;
import com.lwe.backend.world.WorldDtos.CharacterView;
import com.lwe.backend.world.WorldDtos.WorldView;
import com.lwe.backend.world.WorldRegistryService;
import com.lwe.backend.world.WorldRuleException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * M03 event ledger tests (ADR 0003). Covers the calendar correction, the immutable write path, every rejection path
 * (each asserted to write no rows), causal depth and multi-parent tracing, the timeline, and the database backstops
 * (immutability triggers, acyclic cause ordering, same-world foreign keys).
 * Each test creates its own worlds, so tests do not depend on each other.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EventLedgerTest {

    @Autowired
    private EventLedgerService events;

    @Autowired
    private WorldRegistryService registry;

    @Autowired
    private JdbcTemplate jdbc;

    private record Snapshot(long events, long children, long worldRevision) {
    }

    private static void assertRule(ThrowingCallable call, HttpStatus status) {
        assertThatThrownBy(call).isInstanceOfSatisfying(WorldRuleException.class,
                ex -> assertThat(ex.status()).isEqualTo(status));
    }

    private static CreateEventRequest request(long worldRevision, String key, List<ParticipantRequest> participants,
            List<UUID> causes, List<EffectRequest> effects) {
        return new CreateEventRequest(worldRevision, key, "test", "A test event", 0L, 10, "public",
                participants, causes, effects);
    }

    private static CreateEventRequest simple(long worldRevision, String key) {
        return request(worldRevision, key, List.of(), List.of(), List.of());
    }

    private static EffectRequest rename(UUID target, long expectedRevision, String newName) {
        return new EffectRequest("entity_renamed", target, expectedRevision, newName);
    }

    private static EffectRequest archive(UUID target, long expectedRevision) {
        return new EffectRequest("entity_archived", target, expectedRevision, null);
    }

    private Snapshot snapshot(UUID worldId) {
        Long events = jdbc.queryForObject("SELECT count(*) FROM world_events WHERE world_id = ?", Long.class, worldId);
        Long children = jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM event_participants WHERE world_id = ?)
                     + (SELECT count(*) FROM event_causes WHERE world_id = ?)
                     + (SELECT count(*) FROM event_effects WHERE world_id = ?)
                """, Long.class, worldId, worldId, worldId);
        Long revision = jdbc.queryForObject("SELECT revision FROM worlds WHERE id = ?", Long.class, worldId);
        return new Snapshot(events, children, revision);
    }

    private Map<String, Object> entityState(UUID entityId) {
        return jdbc.queryForMap("SELECT name, revision, archived FROM entities WHERE id = ?", entityId);
    }

    /** Asserts the rejected write left the world, its event rows and the target entity exactly as they were. */
    private void assertRejectedWithoutWrites(ThrowingCallable call, HttpStatus status, UUID worldId, UUID entityId) {
        Snapshot before = snapshot(worldId);
        Map<String, Object> entityBefore = entityState(entityId);
        assertRule(call, status);
        assertThat(snapshot(worldId)).isEqualTo(before);
        assertThat(entityState(entityId)).isEqualTo(entityBefore);
    }

    private CharacterView mara(WorldView w) {
        return registry.createCharacter(w.id(), new CharacterRequest("Mara", "npc", "minor"));
    }

    // ---- calendar (ADR 0003 decision 4)

    @Test
    void calendarUsesThreeHundredSixtyFiveDayYear() {
        WorldView w = registry.createWorld("Calendar");

        Integer days = jdbc.queryForObject(
                "SELECT days_per_year FROM world_settings WHERE world_id = ?", Integer.class, w.id());
        Integer legacyColumns = jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_name = 'world_settings' AND column_name IN ('days_per_month', 'months_per_year')
                """, Integer.class);
        assertThat(days).isEqualTo(365);
        assertThat(legacyColumns).isZero();
    }

    // ---- successful writes and read paths

    @Test
    void createsEventWithEffectsAndRecordsRevisionSteps() {
        WorldView w = registry.createWorld("Writes");
        CharacterView mara = mara(w);

        CreatedEventView created = events.createEvent(w.id(),
                request(0L, "rename-1", List.of(new ParticipantRequest(mara.id(), "actor")), List.of(),
                        List.of(rename(mara.id(), 0L, "Mara Vale"))));

        assertThat(created.worldRevision()).isEqualTo(1L);
        assertThat(created.event().event().sequenceNo()).isEqualTo(1L);
        assertThat(created.event().participants()).extracting("role").containsExactly("actor");
        assertThat(created.event().effects()).hasSize(1);
        assertThat(created.event().effects().get(0).revisionBefore()).isZero();
        assertThat(created.event().effects().get(0).revisionAfter()).isEqualTo(1L);
        assertThat(entityState(mara.id())).containsEntry("name", "Mara Vale").containsEntry("revision", 1L);
    }

    @Test
    void archiveEffectUsesExpectedRevisionAndArchivesEntity() {
        WorldView w = registry.createWorld("Archive");
        CharacterView mara = mara(w);
        CreatedEventView first = events.createEvent(w.id(),
                request(0L, "rename", List.of(), List.of(), List.of(rename(mara.id(), 0L, "Mara Vale"))));

        CreatedEventView second = events.createEvent(w.id(),
                request(first.worldRevision(), "archive", List.of(), List.of(), List.of(archive(mara.id(), 1L))));

        assertThat(second.worldRevision()).isEqualTo(2L);
        assertThat(entityState(mara.id())).containsEntry("archived", true).containsEntry("revision", 2L);
    }

    @Test
    void timelineIsOrderedBySequenceAndPaged() {
        WorldView w = registry.createWorld("Timeline");
        long rev = 0L;
        for (int i = 1; i <= 3; i++) {
            rev = events.createEvent(w.id(), simple(rev, "t-" + i)).worldRevision();
        }

        List<EventView> firstPage = events.listEvents(w.id(), 0L, 2);
        List<EventView> secondPage = events.listEvents(w.id(), 2L, 50);

        assertThat(firstPage).extracting(EventView::sequenceNo).containsExactly(1L, 2L);
        assertThat(secondPage).extracting(EventView::sequenceNo).containsExactly(3L);
        assertRule(() -> events.listEvents(w.id(), 0L, 101), HttpStatus.BAD_REQUEST);
        assertRule(() -> events.listEvents(w.id(), -1L, 10), HttpStatus.BAD_REQUEST);
    }

    @Test
    void causalityTracesMultiParentChain() {
        WorldView w = registry.createWorld("Causes");
        CreatedEventView e1 = events.createEvent(w.id(), simple(0L, "e1"));
        CreatedEventView e2 = events.createEvent(w.id(), simple(e1.worldRevision(), "e2"));
        UUID id1 = e1.event().event().id();
        UUID id2 = e2.event().event().id();
        CreatedEventView e3 = events.createEvent(w.id(),
                request(e2.worldRevision(), "e3", List.of(), List.of(id1, id2), List.of()));
        UUID id3 = e3.event().event().id();
        CreatedEventView e4 = events.createEvent(w.id(),
                request(e3.worldRevision(), "e4", List.of(), List.of(id3), List.of()));

        assertThat(e3.event().event().causalDepth()).isEqualTo(1);
        assertThat(e4.event().event().causalDepth()).isEqualTo(2);
        var causality = events.causality(w.id(), e4.event().event().id());
        assertThat(causality.ancestors()).extracting(AncestorView::eventId, AncestorView::distance)
                .containsExactlyInAnyOrder(tuple(id3, 1), tuple(id1, 2), tuple(id2, 2));
    }

    // ---- rejection paths (each writes no rows)

    @Test
    void staleWorldRevisionIsRejectedWithoutWrites() {
        WorldView w = registry.createWorld("Stale world");
        CharacterView mara = mara(w);

        assertRejectedWithoutWrites(() -> events.createEvent(w.id(),
                request(7L, "stale", List.of(new ParticipantRequest(mara.id(), "actor")), List.of(),
                        List.of(rename(mara.id(), 0L, "Changed")))),
                HttpStatus.CONFLICT, w.id(), mara.id());
    }

    @Test
    void duplicateIdempotencyKeyIsRejectedWithoutWrites() {
        WorldView w = registry.createWorld("Idempotent");
        CharacterView mara = mara(w);
        CreatedEventView first = events.createEvent(w.id(), simple(0L, "same-key"));

        assertRejectedWithoutWrites(() -> events.createEvent(w.id(),
                request(first.worldRevision(), "same-key", List.of(), List.of(),
                        List.of(rename(mara.id(), 0L, "Changed")))),
                HttpStatus.CONFLICT, w.id(), mara.id());
    }

    @Test
    void crossWorldParticipantIsRejectedWithoutWrites() {
        WorldView a = registry.createWorld("World A");
        WorldView b = registry.createWorld("World B");
        CharacterView maraA = mara(a);
        CharacterView maraB = mara(b);

        assertRejectedWithoutWrites(() -> events.createEvent(b.id(),
                request(0L, "cross-participant", List.of(new ParticipantRequest(maraA.id(), "actor")),
                        List.of(), List.of())),
                HttpStatus.UNPROCESSABLE_ENTITY, b.id(), maraB.id());
    }

    @Test
    void crossWorldEffectTargetIsRejectedWithoutWrites() {
        WorldView a = registry.createWorld("World A");
        WorldView b = registry.createWorld("World B");
        CharacterView maraA = mara(a);
        CharacterView maraB = mara(b);

        assertRejectedWithoutWrites(() -> events.createEvent(b.id(),
                request(0L, "cross-effect", List.of(), List.of(), List.of(rename(maraA.id(), 0L, "Stolen")))),
                HttpStatus.UNPROCESSABLE_ENTITY, b.id(), maraB.id());
    }

    @Test
    void crossWorldCauseIsRejectedWithoutWrites() {
        WorldView a = registry.createWorld("World A");
        WorldView b = registry.createWorld("World B");
        UUID foreignCause = events.createEvent(a.id(), simple(0L, "a-only")).event().event().id();
        CharacterView maraB = mara(b);

        assertRejectedWithoutWrites(() -> events.createEvent(b.id(),
                request(0L, "cross-cause", List.of(), List.of(foreignCause), List.of())),
                HttpStatus.UNPROCESSABLE_ENTITY, b.id(), maraB.id());
    }

    @Test
    void unknownEffectTypeIsRejectedWithoutWrites() {
        WorldView w = registry.createWorld("Unknown effect");
        CharacterView mara = mara(w);

        assertRejectedWithoutWrites(() -> events.createEvent(w.id(),
                request(0L, "unknown-effect", List.of(), List.of(),
                        List.of(new EffectRequest("entity_moved", mara.id(), 0L, "Elsewhere")))),
                HttpStatus.UNPROCESSABLE_ENTITY, w.id(), mara.id());
    }

    @Test
    void renameWithStaleTargetRevisionIsRejectedWithoutWrites() {
        WorldView w = registry.createWorld("Stale target");
        CharacterView mara = mara(w);

        assertRejectedWithoutWrites(() -> events.createEvent(w.id(),
                request(0L, "stale-target", List.of(), List.of(), List.of(rename(mara.id(), 5L, "Changed")))),
                HttpStatus.CONFLICT, w.id(), mara.id());
    }

    @Test
    void secondEffectFailureRollsBackFirstEffect() {
        WorldView w = registry.createWorld("Partial effects");
        CharacterView mara = mara(w);

        // The rename succeeds (revision 0 to 1) but the archive then expects revision 0, which is stale.
        assertRejectedWithoutWrites(() -> events.createEvent(w.id(),
                request(0L, "partial", List.of(), List.of(),
                        List.of(rename(mara.id(), 0L, "Mara Vale"), archive(mara.id(), 0L)))),
                HttpStatus.CONFLICT, w.id(), mara.id());
    }

    @Test
    void archivedTargetIsRejectedWithoutWrites() {
        WorldView w = registry.createWorld("Archived target");
        CharacterView mara = mara(w);
        CreatedEventView archived = events.createEvent(w.id(),
                request(0L, "archive", List.of(), List.of(), List.of(archive(mara.id(), 0L))));

        assertRejectedWithoutWrites(() -> events.createEvent(w.id(),
                request(archived.worldRevision(), "after-archive", List.of(), List.of(),
                        List.of(rename(mara.id(), 1L, "Ghost")))),
                HttpStatus.UNPROCESSABLE_ENTITY, w.id(), mara.id());
    }

    @Test
    void duplicateParticipantRoleIsRejectedWithoutWrites() {
        WorldView w = registry.createWorld("Duplicate participant");
        CharacterView mara = mara(w);

        assertRejectedWithoutWrites(() -> events.createEvent(w.id(),
                request(0L, "dup-participant",
                        List.of(new ParticipantRequest(mara.id(), "actor"), new ParticipantRequest(mara.id(), "actor")),
                        List.of(), List.of())),
                HttpStatus.UNPROCESSABLE_ENTITY, w.id(), mara.id());
    }

    @Test
    void invalidVisibilityIsRejectedWithoutWrites() {
        WorldView w = registry.createWorld("Visibility");
        CharacterView mara = mara(w);
        CreateEventRequest bad = new CreateEventRequest(0L, "bad-visibility", "test", "Summary", 0L, 10,
                "hidden", List.of(), List.of(), List.of());

        assertRejectedWithoutWrites(() -> events.createEvent(w.id(), bad),
                HttpStatus.BAD_REQUEST, w.id(), mara.id());
    }

    @Test
    void renameWithoutNewNameIsRejectedWithoutWrites() {
        WorldView w = registry.createWorld("Missing name");
        CharacterView mara = mara(w);

        assertRejectedWithoutWrites(() -> events.createEvent(w.id(),
                request(0L, "no-name", List.of(), List.of(),
                        List.of(new EffectRequest("entity_renamed", mara.id(), 0L, null)))),
                HttpStatus.BAD_REQUEST, w.id(), mara.id());
    }

    @Test
    void causalDepthAboveThirtyTwoIsRejectedWithoutWrites() {
        WorldView w = registry.createWorld("Deep chain");
        CharacterView mara = mara(w);
        UUID previous = null;
        long rev = 0L;
        for (int depth = 0; depth <= 32; depth++) {
            List<UUID> causes = previous == null ? List.of() : List.of(previous);
            CreatedEventView created = events.createEvent(w.id(), request(rev, "chain-" + depth, List.of(), causes, List.of()));
            assertThat(created.event().event().causalDepth()).isEqualTo(depth);
            previous = created.event().event().id();
            rev = created.worldRevision();
        }
        final UUID tip = previous;
        final long tipRevision = rev;

        assertRejectedWithoutWrites(() -> events.createEvent(w.id(),
                request(tipRevision, "chain-33", List.of(), List.of(tip), List.of())),
                HttpStatus.UNPROCESSABLE_ENTITY, w.id(), mara.id());
    }

    // ---- database backstops

    @Test
    void eventHistoryIsImmutable() {
        WorldView w = registry.createWorld("Immutable");
        CharacterView mara = mara(w);
        CreatedEventView created = events.createEvent(w.id(),
                request(0L, "immutable", List.of(new ParticipantRequest(mara.id(), "actor")), List.of(),
                        List.of(rename(mara.id(), 0L, "Mara Vale"))));
        UUID eventId = created.event().event().id();

        assertThatThrownBy(() -> jdbc.update("UPDATE world_events SET summary = 'changed' WHERE id = ?", eventId))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM world_events WHERE id = ?", eventId))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE event_effects SET new_name = 'changed' WHERE world_id = ? AND event_id = ?", w.id(), eventId))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update(
                "DELETE FROM event_participants WHERE world_id = ? AND event_id = ?", w.id(), eventId))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void causeLaterThanEffectIsRejectedByDatabase() {
        WorldView w = registry.createWorld("Cycle backstop");
        UUID first = events.createEvent(w.id(), simple(0L, "first")).event().event().id();
        CreatedEventView second = events.createEvent(w.id(), simple(1L, "second"));
        UUID secondId = second.event().event().id();

        // Edge first -> second would point to a later cause. The sequence check makes cycles impossible.
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO event_causes (world_id, event_id, event_sequence_no, cause_event_id, cause_sequence_no)
                VALUES (?, ?, 1, ?, 2)
                """, w.id(), first, secondId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void crossWorldParticipantRowIsRejectedByDatabase() {
        WorldView a = registry.createWorld("World A");
        WorldView b = registry.createWorld("World B");
        CharacterView maraA = mara(a);
        UUID eventB = events.createEvent(b.id(), simple(0L, "b-event")).event().event().id();

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO event_participants (world_id, event_id, entity_id, role) VALUES (?, ?, ?, 'witness')",
                b.id(), eventB, maraA.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void unknownWorldIsNotFound() {
        assertRule(() -> events.createEvent(UUID.randomUUID(), simple(0L, "ghost")), HttpStatus.NOT_FOUND);
    }
}
