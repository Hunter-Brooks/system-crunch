package com.lwe.backend.world;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Write gate for ordinary world edits (ADR 0004 Q4, AC07). While a run is non-terminal, ordinary writes get 409.
 * The scheduler writes inside {@link #asSchedulerWriter}. The check takes a shared lock on the world row, and run
 * creation takes the exclusive lock, so a run cannot start between the check and the ordinary write's commit.
 */
@Component
public class WorldWriteGuard {

    private static final ThreadLocal<Boolean> SCHEDULER_WRITER = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private final JdbcTemplate jdbc;

    public WorldWriteGuard(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Runs a write as the scheduler. The flag is restored when the scope ends, including on failure. */
    public <T> T asSchedulerWriter(Supplier<T> write) {
        Boolean previous = SCHEDULER_WRITER.get();
        SCHEDULER_WRITER.set(Boolean.TRUE);
        try {
            return write.get();
        } finally {
            SCHEDULER_WRITER.set(previous);
        }
    }

    /** Call inside the caller's transaction, before the ordinary write. */
    public void requireOrdinaryWriteAllowed(UUID worldId) {
        if (Boolean.TRUE.equals(SCHEDULER_WRITER.get())) {
            return;
        }
        List<Integer> locked = jdbc.query("SELECT 1 FROM worlds WHERE id = ? FOR SHARE",
                (rs, n) -> rs.getInt(1), worldId);
        if (locked.isEmpty()) {
            throw WorldRuleException.notFound("World not found");
        }
        Integer open = jdbc.queryForObject("""
                SELECT count(*) FROM scheduler_runs
                WHERE world_id = ? AND status NOT IN ('COMPLETED', 'FAILED', 'CANCELLED')
                """, Integer.class, worldId);
        if (open != null && open > 0) {
            throw WorldRuleException.conflict("A scheduler run is active for this world; cancel it before editing");
        }
    }
}
