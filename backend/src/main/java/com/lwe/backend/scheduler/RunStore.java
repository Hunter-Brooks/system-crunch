package com.lwe.backend.scheduler;

import com.lwe.backend.scheduler.SchedulerDtos.JobPayload;
import com.lwe.backend.scheduler.SchedulerDtos.RunView;
import com.lwe.backend.world.WorldRuleException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Shared SQL for runs, jobs and checkpoints. Callers own the transaction. */
@Component
class RunStore {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    record RunState(UUID id, UUID worldId, String status, long targetMinute, long revision, int jobsProcessed,
            int aiCalls) {
    }

    record JobRow(UUID id, long dueMinute, int priority, String status, int attempts, JobPayload payload) {
    }

    private static final RowMapper<RunState> RUN_STATE_ROW = (rs, n) -> new RunState(
            rs.getObject("id", UUID.class), rs.getObject("world_id", UUID.class), rs.getString("status"),
            rs.getLong("target_minute"), rs.getLong("revision"), rs.getInt("jobs_processed"), rs.getInt("ai_calls"));

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    RunStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** Locks the run row for the rest of the transaction. Callers take the run lock before any world or job lock. */
    RunState lockRun(UUID worldId, UUID runId) {
        List<RunState> rows = jdbc.query("""
                SELECT id, world_id, status, target_minute, revision, jobs_processed, ai_calls
                FROM scheduler_runs WHERE id = ? AND world_id = ? FOR UPDATE
                """, RUN_STATE_ROW, runId, worldId);
        if (rows.isEmpty()) {
            throw WorldRuleException.notFound("Run not found in this world");
        }
        return rows.get(0);
    }

    RunView view(UUID worldId, UUID runId) {
        List<RunView> rows = jdbc.query("""
                SELECT id, world_id, status, target_minute, base_world_revision, last_sequence,
                       jobs_processed, ai_calls, diagnostics::text AS diagnostics, revision
                FROM scheduler_runs WHERE id = ? AND world_id = ?
                """, (rs, n) -> new RunView(
                rs.getObject("id", UUID.class), rs.getObject("world_id", UUID.class), rs.getString("status"),
                rs.getLong("target_minute"), rs.getLong("base_world_revision"), rs.getLong("last_sequence"),
                rs.getInt("jobs_processed"), rs.getInt("ai_calls"),
                parse(rs.getString("diagnostics"), MAP_TYPE), rs.getLong("revision")), runId, worldId);
        if (rows.isEmpty()) {
            throw WorldRuleException.notFound("Run not found in this world");
        }
        return rows.get(0);
    }

    void setStatus(UUID runId, String status, Map<String, Object> diagnostics) {
        jdbc.update("""
                UPDATE scheduler_runs
                SET status = ?, diagnostics = ?::jsonb, revision = revision + 1, updated_at = now()
                WHERE id = ?
                """, status, json(diagnostics), runId);
    }

    void addJobProcessed(UUID runId) {
        jdbc.update("UPDATE scheduler_runs SET jobs_processed = jobs_processed + 1, updated_at = now() WHERE id = ?",
                runId);
    }

    void addAiCall(UUID runId) {
        jdbc.update("UPDATE scheduler_runs SET ai_calls = ai_calls + 1, updated_at = now() WHERE id = ?", runId);
    }

    /** Writes the next checkpoint with the current world position. Does not change the run revision. */
    long checkpoint(UUID worldId, UUID runId, UUID jobId) {
        long seq = jdbc.queryForObject("SELECT last_sequence + 1 FROM scheduler_runs WHERE id = ?", Long.class, runId);
        long revision = jdbc.queryForObject("SELECT revision FROM worlds WHERE id = ?", Long.class, worldId);
        long minute = jdbc.queryForObject("SELECT world_minute FROM worlds WHERE id = ?", Long.class, worldId);
        jdbc.update("""
                INSERT INTO run_checkpoints (run_id, world_id, seq, world_revision, world_minute, last_job_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, runId, worldId, seq, revision, minute, jobId);
        jdbc.update("UPDATE scheduler_runs SET last_sequence = ?, updated_at = now() WHERE id = ?", seq, runId);
        return seq;
    }

    void insertJob(UUID id, UUID worldId, UUID runId, long dueMinute, int priority, String idempotencyKey,
            JobPayload payload) {
        jdbc.update("""
                INSERT INTO queue_jobs (id, world_id, run_id, due_minute, priority, status, attempts, payload,
                    idempotency_key)
                VALUES (?, ?, ?, ?, ?, 'PENDING', 0, ?::jsonb, ?)
                """, id, worldId, runId, dueMinute, priority, json(payload), idempotencyKey);
    }

    JobRow lockJob(UUID worldId, UUID jobId) {
        List<JobRow> rows = jdbc.query("""
                SELECT id, due_minute, priority, status, attempts, payload::text AS payload
                FROM queue_jobs WHERE world_id = ? AND id = ? FOR UPDATE
                """, (rs, n) -> new JobRow(rs.getObject("id", UUID.class), rs.getLong("due_minute"),
                rs.getInt("priority"), rs.getString("status"), rs.getInt("attempts"),
                parse(rs.getString("payload"), JobPayload.class)), worldId, jobId);
        if (rows.isEmpty()) {
            throw WorldRuleException.notFound("Job not found in this world");
        }
        return rows.get(0);
    }

    String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Serialization failed", ex);
        }
    }

    <T> T parse(String json, Class<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Stored JSON is unreadable", ex);
        }
    }

    <T> T parse(String json, TypeReference<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Stored JSON is unreadable", ex);
        }
    }
}
