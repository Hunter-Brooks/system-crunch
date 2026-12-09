package com.lwe.backend.knowledge;

import com.lwe.backend.knowledge.KnowledgeDtos.BeliefView;
import com.lwe.backend.knowledge.KnowledgeDtos.CreateFactRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.CreateTransmissionRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.Dimensions;
import com.lwe.backend.knowledge.KnowledgeDtos.DeliveryResultView;
import com.lwe.backend.knowledge.KnowledgeDtos.FactView;
import com.lwe.backend.knowledge.KnowledgeDtos.MaintenanceResultView;
import com.lwe.backend.knowledge.KnowledgeDtos.MemoryView;
import com.lwe.backend.knowledge.KnowledgeDtos.RelationshipHistoryView;
import com.lwe.backend.knowledge.KnowledgeDtos.RelationshipRequest;
import com.lwe.backend.knowledge.KnowledgeDtos.RelationshipView;
import com.lwe.backend.knowledge.KnowledgeDtos.TransmissionView;
import com.lwe.backend.world.WorldRuleException;
import com.lwe.backend.world.WorldWriteGuard;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * M05 knowledge (ADR 0005): canonical facts, transmissions and delivery, beliefs with provenance, memories with
 * retention and consolidation, and directional relationships.
 *
 * <p>Every write locks the world row, then passes the ordinary-write guard (409 while a run is active). Delivery and
 * maintenance never run past the world clock (I12). Each operation is one transaction, so a failure writes nothing.
 * Delivery is idempotent: a transmission moves from scheduled to delivered only once.
 */
@Service
public class KnowledgeService {

    /** Memories at or above this salience are significant: they are retained and never decay. */
    static final int SIGNIFICANT = 60;
    static final int DECAY_PER_DAY = 5;
    static final int DECAYED_BELOW = 10;
    static final int CONSOLIDATION_MIN = 5;
    static final int REINFORCEMENT = 10;
    static final int MINUTES_PER_DAY = 1440;
    static final int MAX_PAGE_SIZE = 100;

    private static final Set<String> CHANNELS = Set.of("word_of_mouth", "messenger", "letter");
    private static final Set<String> CONFIDENTIALITY = Set.of("public", "restricted", "secret");
    /** Most restrictive wins when memories merge. */
    private static final Map<String, Integer> RANK = Map.of("public", 0, "restricted", 1, "secret", 2);

    private record EntityRef(String kind, boolean archived) {
    }

    private record Due(UUID id, UUID recipient, String proposition, UUID factId, Boolean claimedTruth,
            int reliability, int salience, String confidentiality, long deliveryMinute, Boolean factTruth) {
    }

    private record BeliefRef(UUID id, int confidence) {
    }

    private record DecayRow(UUID id, int salience, long lastDecayDay) {
    }

    private record Group(UUID holder, long day) {
    }

    private record Source(UUID id, int salience, String visibility) {
    }

    private record RelRef(UUID id, long revision) {
    }

    private static final RowMapper<FactView> FACT_ROW = (rs, n) -> new FactView(
            rs.getObject("id", UUID.class), rs.getString("proposition"),
            rs.getObject("subject_entity_id", UUID.class), rs.getBoolean("truth"),
            rs.getString("confidentiality"), rs.getLong("revision"));

    private static final RowMapper<TransmissionView> TRANSMISSION_ROW = (rs, n) -> new TransmissionView(
            rs.getObject("id", UUID.class), rs.getObject("source_entity_id", UUID.class),
            rs.getObject("recipient_entity_id", UUID.class), rs.getString("channel"),
            rs.getString("proposition"), rs.getObject("fact_id", UUID.class),
            rs.getObject("claimed_truth", Boolean.class), rs.getInt("reliability"), rs.getInt("salience"),
            rs.getString("confidentiality"), rs.getLong("departure_minute"), rs.getLong("delivery_minute"),
            rs.getString("status"), rs.getObject("delivered_minute", Long.class), rs.getLong("revision"));

    private static final RowMapper<BeliefView> BELIEF_ROW = (rs, n) -> new BeliefView(
            rs.getObject("id", UUID.class), rs.getObject("holder_entity_id", UUID.class),
            rs.getString("proposition"), rs.getObject("fact_id", UUID.class),
            rs.getObject("is_true", Boolean.class), rs.getInt("confidence"),
            rs.getLong("acquired_minute"), rs.getObject("source_transmission_id", UUID.class));

    private static final RowMapper<MemoryView> MEMORY_ROW = (rs, n) -> new MemoryView(
            rs.getObject("id", UUID.class), rs.getObject("holder_entity_id", UUID.class),
            rs.getString("summary"), rs.getInt("salience"), rs.getString("status"),
            rs.getString("visibility"), rs.getLong("at_minute"),
            rs.getObject("source_belief_id", UUID.class));

    private static final RowMapper<Due> DUE_ROW = (rs, n) -> new Due(
            rs.getObject("id", UUID.class), rs.getObject("recipient_entity_id", UUID.class),
            rs.getString("proposition"), rs.getObject("fact_id", UUID.class),
            rs.getObject("claimed_truth", Boolean.class), rs.getInt("reliability"), rs.getInt("salience"),
            rs.getString("confidentiality"), rs.getLong("delivery_minute"),
            rs.getObject("fact_truth", Boolean.class));

    private final JdbcTemplate jdbc;
    private final WorldWriteGuard writeGuard;

    public KnowledgeService(JdbcTemplate jdbc, WorldWriteGuard writeGuard) {
        this.jdbc = jdbc;
        this.writeGuard = writeGuard;
    }

    // ---------------------------------------------------------------- facts

    @Transactional
    public FactView createFact(UUID worldId, CreateFactRequest req) {
        lockWorldForWrite(worldId);
        requireOneOf(req.confidentiality(), CONFIDENTIALITY, "confidentiality");
        if (req.subjectEntityId() != null) {
            requireLive(worldId, req.subjectEntityId());
        }
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO world_facts (id, world_id, proposition, subject_entity_id, truth, confidentiality)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, worldId, req.proposition(), req.subjectEntityId(), req.truth(), req.confidentiality());
        return getFact(worldId, id);
    }

    // ---------------------------------------------------------------- transmissions

    @Transactional
    public TransmissionView createTransmission(UUID worldId, CreateTransmissionRequest req) {
        lockWorldForWrite(worldId);
        requireOneOf(req.channel(), CHANNELS, "channel");
        requireOneOf(req.confidentiality(), CONFIDENTIALITY, "confidentiality");
        if (req.sourceEntityId().equals(req.recipientEntityId())) {
            throw WorldRuleException.badRequest("Source and recipient must be different characters");
        }
        if (req.deliveryMinute() < req.departureMinute()) {
            throw WorldRuleException.badRequest("Delivery cannot be before departure");
        }
        if ((req.factId() == null) != (req.claimedTruth() == null)) {
            throw WorldRuleException.badRequest("A fact link needs claimedTruth, and claimedTruth needs a fact link");
        }
        requireCharacter(worldId, req.sourceEntityId());
        requireCharacter(worldId, req.recipientEntityId());
        if (req.factId() != null) {
            requireFact(worldId, req.factId());
        }
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO information_transmissions (id, world_id, source_entity_id, recipient_entity_id, channel,
                    proposition, fact_id, claimed_truth, reliability, salience, confidentiality,
                    departure_minute, delivery_minute, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'scheduled')
                """, id, worldId, req.sourceEntityId(), req.recipientEntityId(), req.channel(),
                req.proposition(), req.factId(), req.claimedTruth(), req.reliability(), req.salience(),
                req.confidentiality(), req.departureMinute(), req.deliveryMinute());
        return getTransmission(worldId, id);
    }

    /**
     * Delivers every scheduled transmission due by throughMinute. Each delivery creates or reinforces a belief with
     * provenance and creates a memory for the recipient. Replaying the call delivers nothing new.
     */
    @Transactional
    public DeliveryResultView deliver(UUID worldId, long throughMinute) {
        long worldMinute = lockWorldForWrite(worldId);
        requireWithinClock(throughMinute, worldMinute);

        List<Due> due = jdbc.query("""
                SELECT t.id, t.recipient_entity_id, t.proposition, t.fact_id, t.claimed_truth,
                       t.reliability, t.salience, t.confidentiality, t.delivery_minute, f.truth AS fact_truth
                FROM information_transmissions t
                LEFT JOIN world_facts f ON f.world_id = t.world_id AND f.id = t.fact_id
                WHERE t.world_id = ? AND t.status = 'scheduled' AND t.delivery_minute <= ?
                ORDER BY t.delivery_minute, t.id
                FOR UPDATE OF t
                """, DUE_ROW, worldId, throughMinute);

        int created = 0;
        int reinforced = 0;
        int memories = 0;
        for (Due d : due) {
            jdbc.update("""
                    UPDATE information_transmissions
                    SET status = 'delivered', delivered_minute = delivery_minute, revision = revision + 1, updated_at = now()
                    WHERE world_id = ? AND id = ?
                    """, worldId, d.id());

            Boolean isTrue = d.factId() == null ? null : d.claimedTruth().equals(d.factTruth());
            String key = d.factId() == null
                    ? "text:" + normalise(d.proposition())
                    : "fact:" + d.factId() + ":" + d.claimedTruth();
            List<BeliefRef> existing = jdbc.query("""
                    SELECT id, confidence FROM beliefs
                    WHERE world_id = ? AND holder_entity_id = ? AND proposition_key = ?
                    FOR UPDATE
                    """, (rs, n) -> new BeliefRef(rs.getObject("id", UUID.class), rs.getInt("confidence")),
                    worldId, d.recipient(), key);

            UUID beliefId;
            if (existing.isEmpty()) {
                beliefId = UUID.randomUUID();
                jdbc.update("""
                        INSERT INTO beliefs (id, world_id, holder_entity_id, proposition, proposition_key, fact_id,
                            is_true, confidence, acquired_minute, source_transmission_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, beliefId, worldId, d.recipient(), d.proposition(), key, d.factId(), isTrue,
                        d.reliability(), d.deliveryMinute(), d.id());
                created++;
            } else {
                BeliefRef belief = existing.get(0);
                beliefId = belief.id();
                jdbc.update("""
                        UPDATE beliefs SET confidence = ?, revision = revision + 1, updated_at = now()
                        WHERE world_id = ? AND id = ?
                        """, Math.min(100, belief.confidence() + REINFORCEMENT), worldId, beliefId);
                reinforced++;
            }
            jdbc.update("""
                    INSERT INTO belief_evidence (world_id, belief_id, transmission_id, weight)
                    VALUES (?, ?, ?, ?)
                    """, worldId, beliefId, d.id(), d.reliability());
            jdbc.update("""
                    INSERT INTO memories (id, world_id, holder_entity_id, summary, salience, status, visibility,
                        source_belief_id, at_minute, last_decay_day)
                    VALUES (?, ?, ?, ?, ?, 'active', ?, ?, ?, ?)
                    """, UUID.randomUUID(), worldId, d.recipient(), d.proposition(), d.salience(),
                    d.confidentiality(), beliefId, d.deliveryMinute(), d.deliveryMinute() / MINUTES_PER_DAY);
            memories++;
        }
        return new DeliveryResultView(throughMinute, due.size(), created, reinforced, memories);
    }

    // ---------------------------------------------------------------- maintenance

    /**
     * Applies memory decay and consolidation through throughMinute. Decay is 5 salience per elapsed game day for
     * minor memories (salience below 60). A memory that falls below 10 becomes decayed. Consolidation merges each
     * holder's active minor memories from completed days into one summary once there are at least 5. Sources are
     * kept, marked consolidated and linked to the summary. Nothing is deleted.
     */
    @Transactional
    public MaintenanceResultView maintain(UUID worldId, long throughMinute) {
        long worldMinute = lockWorldForWrite(worldId);
        requireWithinClock(throughMinute, worldMinute);
        long currentDay = throughMinute / MINUTES_PER_DAY;

        List<DecayRow> due = jdbc.query("""
                SELECT id, salience, last_decay_day FROM memories
                WHERE world_id = ? AND status = 'active' AND salience < ? AND last_decay_day < ?
                FOR UPDATE
                """, (rs, n) -> new DecayRow(rs.getObject("id", UUID.class), rs.getInt("salience"),
                rs.getLong("last_decay_day")), worldId, SIGNIFICANT, currentDay);
        int decayed = 0;
        int nowDecayed = 0;
        for (DecayRow m : due) {
            long elapsed = currentDay - m.lastDecayDay();
            int salience = (int) Math.max(0, m.salience() - (long) DECAY_PER_DAY * elapsed);
            String status = salience < DECAYED_BELOW ? "decayed" : "active";
            jdbc.update("""
                    UPDATE memories SET salience = ?, status = ?, last_decay_day = ?, revision = revision + 1
                    WHERE world_id = ? AND id = ?
                    """, salience, status, currentDay, worldId, m.id());
            decayed++;
            if ("decayed".equals(status)) {
                nowDecayed++;
            }
        }

        List<Group> groups = jdbc.query("""
                SELECT holder_entity_id, at_minute / 1440 AS game_day FROM memories
                WHERE world_id = ? AND status = 'active' AND salience < 60 AND at_minute / 1440 < ?
                GROUP BY holder_entity_id, at_minute / 1440
                HAVING count(*) >= ?
                ORDER BY holder_entity_id, game_day
                """, (rs, n) -> new Group(rs.getObject("holder_entity_id", UUID.class), rs.getLong("game_day")),
                worldId, currentDay, CONSOLIDATION_MIN);
        int summaries = 0;
        int consolidated = 0;
        for (Group g : groups) {
            List<Source> sources = jdbc.query("""
                    SELECT id, salience, visibility FROM memories
                    WHERE world_id = ? AND holder_entity_id = ? AND status = 'active'
                      AND salience < 60 AND at_minute / 1440 = ?
                    ORDER BY id
                    FOR UPDATE
                    """, (rs, n) -> new Source(rs.getObject("id", UUID.class), rs.getInt("salience"),
                    rs.getString("visibility")), worldId, g.holder(), g.day());
            int maxSalience = 0;
            String visibility = "public";
            for (Source s : sources) {
                maxSalience = Math.max(maxSalience, s.salience());
                if (RANK.get(s.visibility()) > RANK.get(visibility)) {
                    visibility = s.visibility();
                }
            }
            UUID summaryId = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO memories (id, world_id, holder_entity_id, summary, salience, status, visibility,
                        at_minute, last_decay_day)
                    VALUES (?, ?, ?, ?, ?, 'active', ?, ?, ?)
                    """, summaryId, worldId, g.holder(),
                    "Summary of " + sources.size() + " memories from day " + g.day(),
                    maxSalience, visibility, g.day() * MINUTES_PER_DAY, currentDay);
            for (Source s : sources) {
                jdbc.update("""
                        INSERT INTO memory_lineage (world_id, summary_memory_id, source_memory_id)
                        VALUES (?, ?, ?)
                        """, worldId, summaryId, s.id());
                jdbc.update("""
                        UPDATE memories SET status = 'consolidated', revision = revision + 1
                        WHERE world_id = ? AND id = ?
                        """, worldId, s.id());
                consolidated++;
            }
            summaries++;
        }
        return new MaintenanceResultView(throughMinute, decayed, nowDecayed, summaries, consolidated);
    }

    // ---------------------------------------------------------------- relationships

    /**
     * Creates or updates the directional relationship from source to target. expectedRevision must be 0 to create
     * and the current revision to update. Every change appends a history row.
     */
    @Transactional
    public RelationshipView putRelationship(UUID worldId, UUID sourceId, UUID targetId, RelationshipRequest req) {
        long worldMinute = lockWorldForWrite(worldId);
        if (sourceId.equals(targetId)) {
            throw WorldRuleException.badRequest("A relationship needs two different characters");
        }
        requireCharacter(worldId, sourceId);
        requireCharacter(worldId, targetId);
        Dimensions v = req.values();

        List<RelRef> existing = jdbc.query("""
                SELECT id, revision FROM relationships
                WHERE world_id = ? AND source_entity_id = ? AND target_entity_id = ?
                FOR UPDATE
                """, (rs, n) -> new RelRef(rs.getObject("id", UUID.class), rs.getLong("revision")),
                worldId, sourceId, targetId);

        if (existing.isEmpty()) {
            if (req.expectedRevision() != 0L) {
                throw WorldRuleException.conflict("No relationship exists yet; expectedRevision must be 0");
            }
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO relationships (id, world_id, source_entity_id, target_entity_id,
                        trust, affection, fear, loyalty, resentment, respect, revision)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                    """, id, worldId, sourceId, targetId, v.trust(), v.affection(), v.fear(), v.loyalty(),
                    v.resentment(), v.respect());
            recordRelationshipHistory(worldId, id, 1, worldMinute, v);
        } else {
            RelRef rel = existing.get(0);
            if (req.expectedRevision() != rel.revision()) {
                throw WorldRuleException.conflict("Relationship revision mismatch");
            }
            long next = rel.revision() + 1;
            jdbc.update("""
                    UPDATE relationships
                    SET trust = ?, affection = ?, fear = ?, loyalty = ?, resentment = ?, respect = ?,
                        revision = ?, updated_at = now()
                    WHERE world_id = ? AND id = ?
                    """, v.trust(), v.affection(), v.fear(), v.loyalty(), v.resentment(), v.respect(),
                    next, worldId, rel.id());
            recordRelationshipHistory(worldId, rel.id(), next, worldMinute, v);
        }
        return getRelationship(worldId, sourceId, targetId);
    }

    // ---------------------------------------------------------------- reads

    @Transactional(readOnly = true)
    public TransmissionView getTransmission(UUID worldId, UUID transmissionId) {
        List<TransmissionView> rows = jdbc.query("""
                SELECT id, source_entity_id, recipient_entity_id, channel, proposition, fact_id, claimed_truth,
                       reliability, salience, confidentiality, departure_minute, delivery_minute, status,
                       delivered_minute, revision
                FROM information_transmissions WHERE world_id = ? AND id = ?
                """, TRANSMISSION_ROW, worldId, transmissionId);
        if (rows.isEmpty()) {
            throw WorldRuleException.notFound("Transmission not found in this world");
        }
        return rows.get(0);
    }

    /** Beliefs exist only after delivery. Reads return every visibility until M08 (ADR 0005 decision 17). */
    @Transactional(readOnly = true)
    public List<BeliefView> listBeliefs(UUID worldId, UUID holderId) {
        requireExists(worldId, holderId);
        return jdbc.query("""
                SELECT id, holder_entity_id, proposition, fact_id, is_true, confidence, acquired_minute,
                       source_transmission_id
                FROM beliefs WHERE world_id = ? AND holder_entity_id = ?
                ORDER BY acquired_minute, id
                """, BELIEF_ROW, worldId, holderId);
    }

    @Transactional(readOnly = true)
    public List<MemoryView> listMemories(UUID worldId, UUID holderId, int limit) {
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw WorldRuleException.badRequest("Limit must be between 1 and " + MAX_PAGE_SIZE);
        }
        requireExists(worldId, holderId);
        return jdbc.query("""
                SELECT id, holder_entity_id, summary, salience, status, visibility, at_minute, source_belief_id
                FROM memories WHERE world_id = ? AND holder_entity_id = ?
                ORDER BY at_minute, id
                LIMIT ?
                """, MEMORY_ROW, worldId, holderId, limit);
    }

    @Transactional(readOnly = true)
    public RelationshipView getRelationship(UUID worldId, UUID sourceId, UUID targetId) {
        List<RelationshipView> rows = jdbc.query("""
                SELECT source_entity_id, target_entity_id, revision, trust, affection, fear, loyalty, resentment, respect
                FROM relationships WHERE world_id = ? AND source_entity_id = ? AND target_entity_id = ?
                """, (rs, n) -> new RelationshipView(rs.getObject("source_entity_id", UUID.class),
                rs.getObject("target_entity_id", UUID.class), rs.getLong("revision"), dimensions(rs)),
                worldId, sourceId, targetId);
        if (rows.isEmpty()) {
            throw WorldRuleException.notFound("Relationship not found in this world");
        }
        return rows.get(0);
    }

    @Transactional(readOnly = true)
    public List<RelationshipView> listRelationships(UUID worldId, UUID sourceId) {
        requireExists(worldId, sourceId);
        return jdbc.query("""
                SELECT source_entity_id, target_entity_id, revision, trust, affection, fear, loyalty, resentment, respect
                FROM relationships WHERE world_id = ? AND source_entity_id = ?
                ORDER BY target_entity_id
                """, (rs, n) -> new RelationshipView(rs.getObject("source_entity_id", UUID.class),
                rs.getObject("target_entity_id", UUID.class), rs.getLong("revision"), dimensions(rs)),
                worldId, sourceId);
    }

    @Transactional(readOnly = true)
    public List<RelationshipHistoryView> relationshipHistory(UUID worldId, UUID sourceId, UUID targetId) {
        RelationshipView current = getRelationship(worldId, sourceId, targetId);
        return jdbc.query("""
                SELECT h.revision, h.changed_minute, h.trust, h.affection, h.fear, h.loyalty, h.resentment, h.respect
                FROM relationship_history h
                JOIN relationships r ON r.world_id = h.world_id AND r.id = h.relationship_id
                WHERE h.world_id = ? AND r.source_entity_id = ? AND r.target_entity_id = ?
                ORDER BY h.revision
                """, (rs, n) -> new RelationshipHistoryView(rs.getLong("revision"),
                rs.getLong("changed_minute"), dimensions(rs)),
                worldId, current.sourceEntityId(), current.targetEntityId());
    }

    // ---------------------------------------------------------------- helpers

    private FactView getFact(UUID worldId, UUID factId) {
        List<FactView> rows = jdbc.query("""
                SELECT id, proposition, subject_entity_id, truth, confidentiality, revision
                FROM world_facts WHERE world_id = ? AND id = ?
                """, FACT_ROW, worldId, factId);
        if (rows.isEmpty()) {
            throw WorldRuleException.notFound("Fact not found in this world");
        }
        return rows.get(0);
    }

    private void recordRelationshipHistory(UUID worldId, UUID relationshipId, long revision, long minute, Dimensions v) {
        jdbc.update("""
                INSERT INTO relationship_history (id, world_id, relationship_id, revision,
                    trust, affection, fear, loyalty, resentment, respect, changed_minute)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), worldId, relationshipId, revision,
                v.trust(), v.affection(), v.fear(), v.loyalty(), v.resentment(), v.respect(), minute);
    }

    private static Dimensions dimensions(ResultSet rs) throws SQLException {
        return new Dimensions(rs.getInt("trust"), rs.getInt("affection"), rs.getInt("fear"),
                rs.getInt("loyalty"), rs.getInt("resentment"), rs.getInt("respect"));
    }

    /** Locks the world row, then applies the ordinary-write guard. Returns the world clock minute. */
    private long lockWorldForWrite(UUID worldId) {
        List<Long> minutes = jdbc.query("SELECT world_minute FROM worlds WHERE id = ? FOR UPDATE",
                (rs, n) -> rs.getLong(1), worldId);
        if (minutes.isEmpty()) {
            throw WorldRuleException.notFound("World not found");
        }
        writeGuard.requireOrdinaryWriteAllowed(worldId);
        return minutes.get(0);
    }

    private static void requireWithinClock(long throughMinute, long worldMinute) {
        if (throughMinute > worldMinute) {
            throw WorldRuleException.unprocessable(
                    "Knowledge cannot advance past the world clock (" + worldMinute + ")");
        }
    }

    private static void requireOneOf(String value, Set<String> allowed, String field) {
        if (value == null || !allowed.contains(value)) {
            throw WorldRuleException.badRequest(field + " is not allowed");
        }
    }

    private EntityRef entity(UUID worldId, UUID entityId) {
        List<EntityRef> rows = jdbc.query("SELECT kind, archived FROM entities WHERE world_id = ? AND id = ?",
                (rs, n) -> new EntityRef(rs.getString("kind"), rs.getBoolean("archived")), worldId, entityId);
        if (rows.isEmpty()) {
            throw WorldRuleException.notFound("Entity not found in this world");
        }
        return rows.get(0);
    }

    private void requireExists(UUID worldId, UUID entityId) {
        entity(worldId, entityId);
    }

    private void requireLive(UUID worldId, UUID entityId) {
        if (entity(worldId, entityId).archived()) {
            throw WorldRuleException.unprocessable("Archived entities cannot take part in knowledge");
        }
    }

    private void requireCharacter(UUID worldId, UUID entityId) {
        EntityRef e = entity(worldId, entityId);
        if (e.archived()) {
            throw WorldRuleException.unprocessable("Archived entities cannot take part in knowledge");
        }
        if (!"character".equals(e.kind())) {
            throw WorldRuleException.unprocessable("Entity must be a character");
        }
    }

    private void requireFact(UUID worldId, UUID factId) {
        Integer found = jdbc.queryForObject(
                "SELECT count(*) FROM world_facts WHERE world_id = ? AND id = ?", Integer.class, worldId, factId);
        if (found == null || found == 0) {
            throw WorldRuleException.notFound("Fact not found in this world");
        }
    }

    private static String normalise(String text) {
        return text.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
