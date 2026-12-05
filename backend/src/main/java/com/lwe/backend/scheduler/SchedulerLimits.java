package com.lwe.backend.scheduler;

/** Draft limits adopted by ADR 0003 decision 2 and ADR 0004 decision 5. Changes require a new ADR. */
final class SchedulerLimits {

    static final int MAX_JOBS_PER_RUN = 10_000;
    static final int MAX_AI_CALLS = 100;
    /** One attempt plus two retries. */
    static final int MAX_ATTEMPTS = 3;
    static final int MAX_REVISIONS = 3;
    static final int JOBS_PER_TIMESTAMP = 500;
    static final long MAX_RUN_MINUTES = 365L * 1440L;
    /** Reconsideration after a rejected proposal, in game minutes from its due minute (ADR 0004 decision 3). */
    static final int RECONSIDER_DELAY_MINUTES = 60;

    private SchedulerLimits() {
    }
}
