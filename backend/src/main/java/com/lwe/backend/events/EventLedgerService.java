package com.lwe.backend.events;

import com.lwe.backend.events.EventDtos.AncestorView;
import com.lwe.backend.events.EventDtos.CausalityView;
import com.lwe.backend.events.EventDtos.CreateEventRequest;
import com.lwe.backend.events.EventDtos.CreatedEventView;
import com.lwe.backend.events.EventDtos.EffectRequest;
import com.lwe.backend.events.EventDtos.EffectView;
import com.lwe.backend.events.EventDtos.EventDetailView;
import com.lwe.backend.events.EventDtos.EventView;
import com.lwe.backend.events.EventDtos.ParticipantRequest;
import com.lwe.backend.events.EventDtos.ParticipantView;
import com.lwe.backend.world.WorldRegistryService;
import com.lwe.backend.world.WorldRuleException;
import com.lwe.backend.world.WorldWriteGuard;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Immutable event ledger (ADR 0003 decisions 6-8; I02, I09, I15, I16).
 * A write locks the world row, then checks the expected world revision, the idempotency key, participants, causal depth
 * and every effect target's revision. The event, participants, causes, effects and world revision are then written in
 * one transaction. Any rejection throws before the transaction commits, so no rows are written.
 */
@Service
public class EventLedgerService {

    private static final int MAX_CAUSAL_DEPTH = 32;
    private static final int MAX_PAGE_SIZE = 100;
    private static final String ENTITY_RENAMED = "entity_renamed";
    private static final String ENTITY_ARCHIVED = "entity_archived";

    private static final Set<String> VISIBILITIES = Set.of("public", "restricted", "secret");
    private static final Set<String> ROLES = Set.of("actor", "target", "witness");
    private static final Set<String> EFFECT_TYPES = Set.of(ENTITY_RENAMED, ENTITY_ARCHIVED);

    private static final String EVENT_COLUMNS =
            "id, sequence_no, occurred_at_minute, kind, summary, significance, visibility, causal_depth";

    private static final RowMapper<EventView> EVENT_ROW = (rs, n) -> new EventView(
            rs.getObject("id", UUID.class), rs.getLong("sequence_no"), rs.getLong("occurred_at_minute"),
            rs.getString("kind"), rs.getString("summary"), rs.getInt("significance"),
            rs.getString("visibility"), rs.getInt("causal_depth"));

    private static final RowMapper<ParticipantView> PARTICIPANT_ROW = (rs, n) -> new ParticipantView(
            rs.getObject("entity_id", UUID.class), rs.getString("role"));

    private static final RowMapper<EffectView> EFFECT_ROW = (rs, n) -> new EffectView(
            rs.getInt("ordinal"), rs.getString("effect_type"), rs.getObject("target_entity_id", UUID.class),
            rs.getLong("revision_before"), rs.getLong("revision_after"), rs.getString("new_name"));

    private static final RowMapper<AncestorView> ANCESTOR_ROW = (rs, n) -> new AncestorView(
            rs.getObject("id", UUID.class), rs.getLong("sequence_no"), rs.getInt("distance"));

    /** A cause already recorded in this world. */
    private record CauseRef(UUID id, long sequenceNo, int causalDepth) {
    }

    private static final RowMapper<CauseRef> CAUSE_ROW = (rs, n) -> new CauseRef(
            rs.getObject("id", UUID.class), rs.getLong("sequence_no"), rs.getInt("causal_depth"));

    private final JdbcTemplate jdbc;
    private final WorldRegistryService registry;
    private final WorldWriteGuard writeGuard;

    public EventLedgerService(JdbcTemplate jdbc, WorldRegistryService registry, WorldWriteGuard writeGuard) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.writeGuard = writeGuard;
    }

    // ---------------------------------------------------------------- write

    @Transactional
    public CreatedEventView createEvent(UUID worldId, CreateEventRequest req) {
        long worldRevision = lockWorld(worldId);
        writeGuard.requireOrdinaryWriteAllowed(worldId);
        if (req.expectedWorldRevision() != worldRevision) {
            throw WorldRuleException.conflict("World revision mismatch");
        }

        List<ParticipantRequest> participants = orEmpty(req.participants());
        List<UUID> causeIds = orEmpty(req.causeEventIds());
        List<EffectRequest> effects = orEmpty(req.effects());

        validateShape(req, participants, effects);
        requireUnusedIdempotencyKey(worldId, req.idempotencyKey());
        validateParticipants(worldId, participants);
        List<CauseRef> causes = loadCauses(worldId, causeIds);
        int depth = causes.stream().mapToInt(c -> c.causalDepth() + 1).max().orElse(0);
        if (depth > MAX_CAUSAL_DEPTH) {
            throw WorldRuleException.unprocessable("Causal depth would exceed " + MAX_CAUSAL_DEPTH);
        }
        for (EffectRequest effect : effects) {
            requireLiveEntity(worldId, effect.targetEntityId());
        }

        long sequenceNo = jdbc.queryForObject(
                "SELECT COALESCE(MAX(sequence_no), 0) + 1 FROM world_events WHERE world_id = ?", Long.class, worldId);
        UUID eventId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO world_events (id, world_id, sequence_no, occurred_at_minute, kind, summary,
                    significance, visibility, causal_depth, idempotency_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, eventId, worldId, sequenceNo, req.occurredAtMinute(), req.kind(), req.summary(),
                req.significance(), req.visibility(), depth, req.idempotencyKey());

        for (ParticipantRequest p : participants) {
            jdbc.update("INSERT INTO event_participants (world_id, event_id, entity_id, role) VALUES (?, ?, ?, ?)",
                    worldId, eventId, p.entityId(), p.role());
        }
        for (CauseRef cause : causes) {
            jdbc.update("""
                    INSERT INTO event_causes (world_id, event_id, event_sequence_no, cause_event_id, cause_sequence_no)
                    VALUES (?, ?, ?, ?, ?)
                    """, worldId, eventId, sequenceNo, cause.id(), cause.sequenceNo());
        }
        for (int i = 0; i < effects.size(); i++) {
            applyEffect(worldId, eventId, i, effects.get(i));
        }

        jdbc.update("UPDATE worlds SET revision = revision + 1, updated_at = now() WHERE id = ?", worldId);
        return new CreatedEventView(loadDetail(worldId, eventId), worldRevision + 1);
    }

    private void applyEffect(UUID worldId, UUID eventId, int ordinal, EffectRequest effect) {
        long before = effect.expectedRevision();
        boolean rename = ENTITY_RENAMED.equals(effect.type());
        int updated = rename
                ? jdbc.update("""
                        UPDATE entities SET name = ?, revision = revision + 1, updated_at = now()
                        WHERE world_id = ? AND id = ? AND revision = ? AND NOT archived
                        """, effect.newName(), worldId, effect.targetEntityId(), before)
                : jdbc.update("""
                        UPDATE entities SET archived = true, revision = revision + 1, updated_at = now()
                        WHERE world_id = ? AND id = ? AND revision = ? AND NOT archived
                        """, worldId, effect.targetEntityId(), before);
        if (updated == 0) {
            throw WorldRuleException.conflict("Effect target revision mismatch or entity already archived");
        }
        jdbc.update("""
                INSERT INTO event_effects (world_id, event_id, ordinal, effect_type, target_entity_id,
                    revision_before, revision_after, new_name)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, worldId, eventId, ordinal, effect.type(), effect.targetEntityId(), before, before + 1,
                rename ? effect.newName() : null);
    }

    // ---------------------------------------------------------------- read

    @Transactional(readOnly = true)
    public List<EventView> listEvents(UUID worldId, long afterSequence, int limit) {
        registry.findWorld(worldId);
        if (afterSequence < 0) {
            throw WorldRuleException.badRequest("afterSequence must be zero or greater");
        }
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw WorldRuleException.badRequest("limit must be between 1 and " + MAX_PAGE_SIZE);
        }
        return jdbc.query("SELECT " + EVENT_COLUMNS + """
                 FROM world_events WHERE world_id = ? AND sequence_no > ?
                ORDER BY sequence_no LIMIT ?
                """, EVENT_ROW, worldId, afterSequence, limit);
    }

    @Transactional(readOnly = true)
    public EventDetailView getEvent(UUID worldId, UUID eventId) {
        registry.findWorld(worldId);
        return loadDetail(worldId, eventId);
    }

    /** Walks causes transitively (multi-parent chains, AC13). The graph is acyclic by construction (sequences strictly increase). */
    @Transactional(readOnly = true)
    public CausalityView causality(UUID worldId, UUID eventId) {
        registry.findWorld(worldId);
        requireEvent(worldId, eventId);
        List<AncestorView> ancestors = jdbc.query("""
                WITH RECURSIVE ancestors(cause_event_id, distance) AS (
                    SELECT c.cause_event_id, 1
                    FROM event_causes c
                    WHERE c.world_id = ? AND c.event_id = ?
                    UNION
                    SELECT c.cause_event_id, a.distance + 1
                    FROM ancestors a
                    JOIN event_causes c ON c.world_id = ? AND c.event_id = a.cause_event_id
                    WHERE a.distance < """ + (MAX_CAUSAL_DEPTH + 1) + """
                )
                SELECT e.id, e.sequence_no, MIN(a.distance) AS distance
                FROM ancestors a
                JOIN world_events e ON e.world_id = ? AND e.id = a.cause_event_id
                GROUP BY e.id, e.sequence_no
                ORDER BY e.sequence_no
                """, ANCESTOR_ROW, worldId, eventId, worldId, worldId);
        return new CausalityView(eventId, ancestors);
    }

    // ---------------------------------------------------------------- validation helpers

    private void validateShape(CreateEventRequest req, List<ParticipantRequest> participants,
            List<EffectRequest> effects) {
        if (!VISIBILITIES.contains(req.visibility())) {
            throw WorldRuleException.badRequest("visibility must be public, restricted or secret");
        }
        for (ParticipantRequest p : participants) {
            if (!ROLES.contains(p.role())) {
                throw WorldRuleException.badRequest("participant role must be actor, target or witness");
            }
        }
        for (EffectRequest effect : effects) {
            if (!EFFECT_TYPES.contains(effect.type())) {
                throw WorldRuleException.unprocessable(
                        "Unsupported effect type; the closed catalog is entity_renamed and entity_archived");
            }
            boolean rename = ENTITY_RENAMED.equals(effect.type());
            if (rename && (effect.newName() == null || effect.newName().isBlank())) {
                throw WorldRuleException.badRequest("entity_renamed requires a newName");
            }
            if (!rename && effect.newName() != null) {
                throw WorldRuleException.badRequest("entity_archived must not carry a newName");
            }
        }
    }

    private void requireUnusedIdempotencyKey(UUID worldId, String key) {
        Integer used = jdbc.queryForObject(
                "SELECT count(*) FROM world_events WHERE world_id = ? AND idempotency_key = ?",
                Integer.class, worldId, key);
        if (used != null && used > 0) {
            throw WorldRuleException.conflict("Idempotency key already used in this world");
        }
    }

    private void validateParticipants(UUID worldId, List<ParticipantRequest> participants) {
        Set<String> seen = new HashSet<>();
        for (ParticipantRequest p : participants) {
            if (!seen.add(p.entityId() + ":" + p.role())) {
                throw WorldRuleException.unprocessable("Duplicate participant role for the same entity");
            }
            requireLiveEntity(worldId, p.entityId());
        }
    }

    private List<CauseRef> loadCauses(UUID worldId, List<UUID> causeIds) {
        if (new HashSet<>(causeIds).size() != causeIds.size()) {
            throw WorldRuleException.unprocessable("Duplicate cause event");
        }
        List<CauseRef> causes = new ArrayList<>();
        for (UUID causeId : causeIds) {
            List<CauseRef> rows = jdbc.query(
                    "SELECT id, sequence_no, causal_depth FROM world_events WHERE world_id = ? AND id = ?",
                    CAUSE_ROW, worldId, causeId);
            if (rows.isEmpty()) {
                throw WorldRuleException.unprocessable("Cause must be an event in this world");
            }
            causes.add(rows.get(0));
        }
        return causes;
    }

    private long lockWorld(UUID worldId) {
        List<Long> revisions = jdbc.query(
                "SELECT revision FROM worlds WHERE id = ? FOR UPDATE", (rs, n) -> rs.getLong("revision"), worldId);
        if (revisions.isEmpty()) {
            throw WorldRuleException.notFound("World not found");
        }
        return revisions.get(0);
    }

    /** Rejects references to entities in another world, or to archived entities (I01, I17). */
    private void requireLiveEntity(UUID worldId, UUID entityId) {
        Integer live = jdbc.queryForObject(
                "SELECT count(*) FROM entities WHERE world_id = ? AND id = ? AND NOT archived",
                Integer.class, worldId, entityId);
        if (live == null || live == 0) {
            throw WorldRuleException.unprocessable("Referenced entity is not a live entity in this world");
        }
    }

    private void requireEvent(UUID worldId, UUID eventId) {
        Integer found = jdbc.queryForObject(
                "SELECT count(*) FROM world_events WHERE world_id = ? AND id = ?", Integer.class, worldId, eventId);
        if (found == null || found == 0) {
            throw WorldRuleException.notFound("Event not found in this world");
        }
    }

    private EventDetailView loadDetail(UUID worldId, UUID eventId) {
        List<EventView> rows = jdbc.query(
                "SELECT " + EVENT_COLUMNS + " FROM world_events WHERE world_id = ? AND id = ?",
                EVENT_ROW, worldId, eventId);
        if (rows.isEmpty()) {
            throw WorldRuleException.notFound("Event not found in this world");
        }
        List<ParticipantView> participants = jdbc.query("""
                SELECT entity_id, role FROM event_participants
                WHERE world_id = ? AND event_id = ? ORDER BY role, entity_id
                """, PARTICIPANT_ROW, worldId, eventId);
        List<UUID> causes = jdbc.query("""
                SELECT cause_event_id FROM event_causes
                WHERE world_id = ? AND event_id = ? ORDER BY cause_sequence_no
                """, (rs, n) -> rs.getObject("cause_event_id", UUID.class), worldId, eventId);
        List<EffectView> effects = jdbc.query("""
                SELECT ordinal, effect_type, target_entity_id, revision_before, revision_after, new_name
                FROM event_effects WHERE world_id = ? AND event_id = ? ORDER BY ordinal
                """, EFFECT_ROW, worldId, eventId);
        return new EventDetailView(rows.get(0), participants, causes, effects);
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }
}
