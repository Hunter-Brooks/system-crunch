package com.lwe.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lwe.backend.knowledge.KnowledgeDtos.BeliefView;
import com.lwe.backend.knowledge.KnowledgeDtos.CreateFactRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.CreateTransmissionRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.Dimensions;
import com.lwe.backend.knowledge.KnowledgeDtos.DeliveryResultView;
import com.lwe.backend.knowledge.KnowledgeDtos.FactView;
import com.lwe.backend.knowledge.KnowledgeDtos.MaintenanceResultView;
import com.lwe.backend.knowledge.KnowledgeDtos.MemoryView;
import com.lwe.backend.knowledge.KnowledgeDtos.RelationshipRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.RelationshipView;
import com.lwe.backend.knowledge.KnowledgeDtos.TransmissionView;
import com.lwe.backend.knowledge.KnowledgeService;
import com.lwe.backend.scheduler.RunService;
import com.lwe.backend.scheduler.SchedulerDtos.CreateRunRequest;
import com.lwe.backend.scheduler.SchedulerDtos.RunView;
import com.lwe.backend.world.WorldDtos.CharacterRequest;
import com.lwe.backend.world.WorldDtos.WorldView;
import com.lwe.backend.world.WorldRegistryService;
import com.lwe.backend.world.WorldRuleException;
import java.util.List;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * M05 knowledge tests (ADR 0005). Covers AC02 (no knowledge before delivery, true, false and unknown beliefs, and
 * cross-world rejection), AC23 (significant memories survive decay, consolidation keeps lineage and the most
 * restrictive visibility, nothing is deleted), idempotent delivery (crash replay), the world clock limit (I12), the
 * ordinary-write guard (AC07), holder isolation, directional relationships with history, and immutability backstops.
 * Each test creates its own worlds, so tests do not depend on each other.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class KnowledgeTest {

    private static final int MINUTES_PER_DAY = 1440;

    @Autowired
    private KnowledgeService knowledge;

    @Autowired
    private WorldRegistryService registry;

    @Autowired
    private RunService runs;

    @Autowired
    private JdbcTemplate jdbc;

    private static void assertRule(ThrowingCallable call, HttpStatus status) {
        assertThatThrownBy(call).isInstanceOfSatisfying(WorldRuleException.class,
                ex -> assertThat(ex.status()).isEqualTo(status));
    }

    private UUID world(String name, long worldMinute) {
        WorldView w = registry.createWorld(name);
        jdbc.update("UPDATE worlds SET world_minute = ? WHERE id = ?", worldMinute, w.id());
        return w.id();
    }

    private UUID character(UUID worldId, String name) {
        return registry.createCharacter(worldId, new CharacterRequest(name, "npc", "minor")).id();
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0L : n;
    }

    private long transmissionCount(UUID worldId) {
        return count("SELECT count(*) FROM information_transmissions WHERE world_id = ?", worldId);
    }

    private long beliefCount(UUID worldId) {
        return count("SELECT count(*) FROM beliefs WHERE world_id = ?", worldId);
    }

    private long memoryCount(UUID worldId) {
        return count("SELECT count(*) FROM memories WHERE world_id = ?", worldId);
    }

    private long relationshipHistoryCount(UUID worldId) {
        return count("SELECT count(*) FROM relationship_history WHERE world_id = ?", worldId);
    }

    private long revision(UUID worldId) {
        return count("SELECT revision FROM worlds WHERE id = ?", worldId);
    }

    /** Text-only rumour (no linked fact). */
    private static CreateTransmissionRequest rumour(UUID source, UUID recipient, String proposition, int reliability,
            int salience, String confidentiality, long departure, long delivery) {
        return new CreateTransmissionRequest(source, recipient, "word_of_mouth", proposition, null, null,
                reliability, salience, confidentiality, departure, delivery);
    }

    private static CreateTransmissionRequest linked(UUID source, UUID recipient, String proposition, UUID fact,
            boolean claimedTruth, long delivery) {
        return new CreateTransmissionRequest(source, recipient, "messenger", proposition, fact, claimedTruth,
                70, 50, "public", 0L, delivery);
    }

    private static Dimensions values(int trust, int affection, int fear, int loyalty, int resentment, int respect) {
        return new Dimensions(trust, affection, fear, loyalty, resentment, respect);
    }

    // ---- AC02: knowledge exists only after delivery

    @Test
    void beliefAppearsOnlyAfterDeliveryAndIsPrivateToHolder() {
        UUID w = world("Delivery", 100L);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        UUID carol = character(w, "Carol");
        TransmissionView tx = knowledge.createTransmission(w,
                rumour(alice, bob, "The well is poisoned", 60, 40, "public", 10L, 80L));

        DeliveryResultView early = knowledge.deliver(w, 50L);
        assertThat(early.delivered()).isZero();
        assertThat(knowledge.listBeliefs(w, bob)).isEmpty();
        assertThat(knowledge.listMemories(w, bob, 10)).isEmpty();
        assertThat(knowledge.getTransmission(w, tx.id()).status()).isEqualTo("scheduled");

        DeliveryResultView due = knowledge.deliver(w, 80L);
        assertThat(due.delivered()).isEqualTo(1);
        assertThat(due.beliefsCreated()).isEqualTo(1);
        assertThat(due.memoriesCreated()).isEqualTo(1);

        List<BeliefView> beliefs = knowledge.listBeliefs(w, bob);
        assertThat(beliefs).hasSize(1);
        BeliefView belief = beliefs.get(0);
        assertThat(belief.sourceTransmissionId()).isEqualTo(tx.id());
        assertThat(belief.confidence()).isEqualTo(60);
        assertThat(belief.isTrue()).isNull();
        assertThat(belief.acquiredMinute()).isEqualTo(80L);
        assertThat(knowledge.getTransmission(w, tx.id()).status()).isEqualTo("delivered");

        assertThat(knowledge.listBeliefs(w, carol)).isEmpty();
        assertThat(knowledge.listMemories(w, carol, 10)).isEmpty();
    }

    @Test
    void replayedDeliveryCreatesNoDuplicateBelief() {
        UUID w = world("Replay", 100L);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        knowledge.createTransmission(w, rumour(alice, bob, "The bridge is out", 60, 40, "public", 0L, 20L));

        knowledge.deliver(w, 100L);
        DeliveryResultView replay = knowledge.deliver(w, 100L);

        assertThat(replay.delivered()).isZero();
        assertThat(beliefCount(w)).isEqualTo(1);
        assertThat(memoryCount(w)).isEqualTo(1);
    }

    @Test
    void rumourContradictingFactIsFalseBeliefAndUnlinkedRumourIsUnknown() {
        UUID w = world("Truth", 100L);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        UUID carol = character(w, "Carol");
        FactView fact = knowledge.createFact(w,
                new CreateFactRequest("The bridge is intact", null, true, "public"));

        knowledge.createTransmission(w, linked(alice, bob, "The bridge is intact", fact.id(), false, 10L));
        knowledge.createTransmission(w, linked(alice, carol, "The bridge is intact", fact.id(), true, 10L));
        knowledge.createTransmission(w, rumour(carol, bob, "Something moved under the bridge", 50, 30, "public", 0L, 10L));
        knowledge.deliver(w, 10L);

        List<BeliefView> bobBeliefs = knowledge.listBeliefs(w, bob);
        assertThat(bobBeliefs).extracting(BeliefView::isTrue).containsExactlyInAnyOrder(false, null);
        assertThat(knowledge.listBeliefs(w, carol)).extracting(BeliefView::isTrue).containsExactly(true);
    }

    @Test
    void repeatDeliveryOfSamePropositionReinforcesBeliefWithEvidence() {
        UUID w = world("Reinforce", 100L);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        UUID dan = character(w, "Dan");
        knowledge.createTransmission(w, rumour(alice, bob, "The well is poisoned", 40, 30, "public", 0L, 30L));
        knowledge.createTransmission(w, rumour(dan, bob, "  the WELL is   poisoned ", 30, 30, "public", 0L, 60L));

        DeliveryResultView result = knowledge.deliver(w, 100L);

        assertThat(result.beliefsCreated()).isEqualTo(1);
        assertThat(result.beliefsReinforced()).isEqualTo(1);
        List<BeliefView> beliefs = knowledge.listBeliefs(w, bob);
        assertThat(beliefs).hasSize(1);
        assertThat(beliefs.get(0).confidence()).isEqualTo(50);
        assertThat(count("SELECT count(*) FROM belief_evidence WHERE world_id = ?", w)).isEqualTo(2L);
    }

    @Test
    void transmissionBetweenDifferentWorldsIsRejectedWithoutWrites() {
        UUID a = world("World A", 0L);
        UUID b = world("World B", 0L);
        UUID maraA = character(a, "Mara");
        UUID tomB = character(b, "Tom");

        assertRule(() -> knowledge.createTransmission(b, rumour(maraA, tomB, "Hidden", 50, 50, "public", 0L, 0L)),
                HttpStatus.NOT_FOUND);
        assertThat(transmissionCount(b)).isZero();
        assertThat(transmissionCount(a)).isZero();
    }

    @Test
    void invalidTransmissionsAreRejectedWithoutWrites() {
        UUID w = world("Invalid", 0L);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        FactView fact = knowledge.createFact(w, new CreateFactRequest("Fact", null, true, "public"));

        assertRule(() -> knowledge.createTransmission(w, rumour(alice, alice, "Self", 50, 50, "public", 0L, 0L)),
                HttpStatus.BAD_REQUEST);
        assertRule(() -> knowledge.createTransmission(w, rumour(alice, bob, "Late", 50, 50, "public", 10L, 5L)),
                HttpStatus.BAD_REQUEST);
        assertRule(() -> knowledge.createTransmission(w, new CreateTransmissionRequest(alice, bob, "smoke_signal",
                "Odd", null, null, 50, 50, "public", 0L, 0L)), HttpStatus.BAD_REQUEST);
        assertRule(() -> knowledge.createTransmission(w, new CreateTransmissionRequest(alice, bob, "letter",
                "Fact without claim", fact.id(), null, 50, 50, "public", 0L, 0L)), HttpStatus.BAD_REQUEST);
        assertRule(() -> knowledge.createTransmission(w, new CreateTransmissionRequest(alice, bob, "letter",
                "Claim without fact", null, true, 50, 50, "public", 0L, 0L)), HttpStatus.BAD_REQUEST);
        assertRule(() -> knowledge.createTransmission(w, rumour(alice, bob, "Secret", 50, 50, "top_secret", 0L, 0L)),
                HttpStatus.BAD_REQUEST);
        assertThat(transmissionCount(w)).isZero();
    }

    @Test
    void deliveryBeyondWorldClockIsRejectedWithoutWrites() {
        UUID w = world("Clock", 100L);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        knowledge.createTransmission(w, rumour(alice, bob, "Future", 50, 50, "public", 0L, 50L));

        assertRule(() -> knowledge.deliver(w, 101L), HttpStatus.UNPROCESSABLE_ENTITY);
        assertRule(() -> knowledge.maintain(w, 101L), HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(beliefCount(w)).isZero();
        assertThat(count("SELECT count(*) FROM information_transmissions WHERE world_id = ? AND status = 'delivered'",
                w)).isZero();
    }

    // ---- AC23: memory retention, decay and consolidation

    @Test
    void significantMemorySurvivesDecayAndMinorMemoryDecaysToZero() {
        UUID w = world("Decay", 20L * MINUTES_PER_DAY);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        knowledge.createTransmission(w, rumour(alice, bob, "Significant news", 50, 80, "public", 0L, 0L));
        knowledge.createTransmission(w, rumour(alice, bob, "Minor gossip", 50, 30, "public", 0L, 0L));
        knowledge.deliver(w, 0L);

        MaintenanceResultView result = knowledge.maintain(w, 10L * MINUTES_PER_DAY);
        assertThat(result.memoriesDecayed()).isEqualTo(1);
        assertThat(result.memoriesNowDecayed()).isEqualTo(1);

        List<MemoryView> memories = knowledge.listMemories(w, bob, 10);
        assertThat(memories).hasSize(2);
        MemoryView significant = memories.stream().filter(m -> m.summary().equals("Significant news")).findFirst()
                .orElseThrow();
        MemoryView minor = memories.stream().filter(m -> m.summary().equals("Minor gossip")).findFirst()
                .orElseThrow();
        assertThat(significant.salience()).isEqualTo(80);
        assertThat(significant.status()).isEqualTo("active");
        assertThat(minor.salience()).isZero();
        assertThat(minor.status()).isEqualTo("decayed");

        knowledge.maintain(w, 12L * MINUTES_PER_DAY);
        MemoryView stillDecayed = knowledge.listMemories(w, bob, 10).stream()
                .filter(m -> m.summary().equals("Minor gossip")).findFirst().orElseThrow();
        assertThat(stillDecayed.status()).isEqualTo("decayed");
        assertThat(stillDecayed.salience()).isZero();
        assertThat(memoryCount(w)).isEqualTo(2L);
    }

    @Test
    void consolidationKeepsLineageMostRestrictiveVisibilityAndDeletesNothing() {
        UUID w = world("Consolidate", 3L * MINUTES_PER_DAY);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        for (int i = 1; i <= 5; i++) {
            String confidentiality = i == 3 ? "secret" : "public";
            knowledge.createTransmission(w,
                    rumour(alice, bob, "Rumour " + i, 50, 20, confidentiality, 100L, 100L));
        }
        assertThat(knowledge.deliver(w, 100L).memoriesCreated()).isEqualTo(5);

        MaintenanceResultView result = knowledge.maintain(w, MINUTES_PER_DAY);

        assertThat(result.summariesCreated()).isEqualTo(1);
        assertThat(result.memoriesConsolidated()).isEqualTo(5);
        assertThat(result.memoriesDecayed()).isEqualTo(5);
        assertThat(result.memoriesNowDecayed()).isZero();

        List<MemoryView> memories = knowledge.listMemories(w, bob, 100);
        assertThat(memories).hasSize(6);
        MemoryView summary = memories.stream().filter(m -> m.summary().startsWith("Summary of 5 memories"))
                .findFirst().orElseThrow();
        assertThat(summary.visibility()).isEqualTo("secret");
        assertThat(summary.status()).isEqualTo("active");
        assertThat(summary.salience()).isEqualTo(15);
        assertThat(memories.stream().filter(m -> m.status().equals("consolidated")).count()).isEqualTo(5L);

        assertThat(count("SELECT count(*) FROM memory_lineage WHERE world_id = ? AND summary_memory_id = ?", w,
                summary.id())).isEqualTo(5L);
        assertThat(memoryCount(w)).isEqualTo(6L);

        assertThatThrownBy(() -> jdbc.update(
                "UPDATE memory_lineage SET source_memory_id = source_memory_id WHERE world_id = ?", w))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void consolidationNeedsFiveMinorMemoriesOnOneDay() {
        UUID w = world("Threshold", 3L * MINUTES_PER_DAY);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        for (int i = 1; i <= 4; i++) {
            knowledge.createTransmission(w, rumour(alice, bob, "Few " + i, 50, 20, "public", 100L, 100L));
        }
        knowledge.deliver(w, 100L);

        MaintenanceResultView result = knowledge.maintain(w, MINUTES_PER_DAY);

        assertThat(result.summariesCreated()).isZero();
        assertThat(memoryCount(w)).isEqualTo(4L);
    }

    // ---- AC07 and I12 safeguards

    @Test
    void activeRunBlocksKnowledgeWritesWithoutWrites() {
        UUID w = world("Guarded", 0L);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        RunView run = runs.createRun(w, new CreateRunRequest(revision(w), 60L));
        assertThat(run.status()).isNotIn("COMPLETED", "FAILED", "CANCELLED");

        assertRule(() -> knowledge.createFact(w, new CreateFactRequest("Blocked", null, true, "public")),
                HttpStatus.CONFLICT);
        assertRule(() -> knowledge.createTransmission(w, rumour(alice, bob, "Blocked", 50, 50, "public", 0L, 0L)),
                HttpStatus.CONFLICT);
        assertRule(() -> knowledge.deliver(w, 100L), HttpStatus.CONFLICT);
        assertRule(() -> knowledge.maintain(w, 100L), HttpStatus.CONFLICT);
        assertRule(() -> knowledge.putRelationship(w, alice, bob, new RelationshipRequest(0L, values(0, 0, 0, 0, 0, 0))),
                HttpStatus.CONFLICT);
        assertThat(count("SELECT count(*) FROM world_facts WHERE world_id = ?", w)).isZero();
        assertThat(transmissionCount(w)).isZero();
        assertThat(relationshipHistoryCount(w)).isZero();
    }

    @Test
    void unknownWorldIsNotFoundForKnowledgeWrites() {
        assertRule(() -> knowledge.deliver(UUID.randomUUID(), 0L), HttpStatus.NOT_FOUND);
    }

    @Test
    void memoryLimitIsValidated() {
        UUID w = world("Limit", 0L);
        UUID bob = character(w, "Bob");
        assertRule(() -> knowledge.listMemories(w, bob, 0), HttpStatus.BAD_REQUEST);
        assertRule(() -> knowledge.listMemories(w, bob, 101), HttpStatus.BAD_REQUEST);
    }

    // ---- relationships (directional, revisioned, with history)

    @Test
    void relationshipIsDirectionalRevisionedAndKeepsHistory() {
        UUID w = world("Relationships", 0L);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");

        RelationshipView created = knowledge.putRelationship(w, alice, bob,
                new RelationshipRequest(0L, values(10, 20, 30, 40, 50, 60)));
        assertThat(created.revision()).isEqualTo(1L);

        RelationshipView updated = knowledge.putRelationship(w, alice, bob,
                new RelationshipRequest(1L, values(-10, 20, 30, 40, 50, 60)));
        assertThat(updated.revision()).isEqualTo(2L);
        assertThat(updated.values().trust()).isEqualTo(-10);
        assertThat(knowledge.relationshipHistory(w, alice, bob)).hasSize(2);

        assertRule(() -> knowledge.putRelationship(w, alice, bob,
                new RelationshipRequest(1L, values(99, 99, 99, 99, 99, 99))), HttpStatus.CONFLICT);
        assertThat(knowledge.getRelationship(w, alice, bob).values().trust()).isEqualTo(-10);
        assertThat(knowledge.relationshipHistory(w, alice, bob)).hasSize(2);

        assertRule(() -> knowledge.putRelationship(w, bob, alice,
                new RelationshipRequest(3L, values(0, 0, 0, 0, 0, 0))), HttpStatus.CONFLICT);
        assertRule(() -> knowledge.getRelationship(w, bob, alice), HttpStatus.NOT_FOUND);
        assertRule(() -> knowledge.putRelationship(w, alice, alice,
                new RelationshipRequest(0L, values(0, 0, 0, 0, 0, 0))), HttpStatus.BAD_REQUEST);
        assertThat(knowledge.listRelationships(w, alice)).hasSize(1);
        assertThat(relationshipHistoryCount(w)).isEqualTo(2L);
    }

    // ---- immutability backstops

    @Test
    void knowledgeHistoryIsImmutable() {
        UUID w = world("Immutable", 0L);
        UUID alice = character(w, "Alice");
        UUID bob = character(w, "Bob");
        FactView fact = knowledge.createFact(w, new CreateFactRequest("Immutable fact", null, true, "public"));
        knowledge.putRelationship(w, alice, bob, new RelationshipRequest(0L, values(0, 0, 0, 0, 0, 0)));

        assertThatThrownBy(() -> jdbc.update("UPDATE world_facts SET truth = false WHERE id = ?", fact.id()))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM world_facts WHERE id = ?", fact.id()))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM relationship_history WHERE world_id = ?", w))
                .isInstanceOf(DataAccessException.class);
    }
}
