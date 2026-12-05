package com.lwe.backend.scheduler;

import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/**
 * Crash-injection points for tests (AC06). Named points: before-inference, before-record, before-commit,
 * between-jobs. In production the hook is a no-op.
 */
@Component
public class SchedulerFaults {

    private volatile Consumer<String> hook = point -> {
    };

    public void install(Consumer<String> hook) {
        this.hook = hook;
    }

    public void reset() {
        this.hook = point -> {
        };
    }

    void at(String point) {
        hook.accept(point);
    }
}
