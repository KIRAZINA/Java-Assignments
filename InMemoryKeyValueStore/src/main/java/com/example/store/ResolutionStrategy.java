package com.example.store;

/**
 * Conflict-resolution strategies for the distributed-systems simulation.
 *
 * <p>Java 17 sealed types restrict the permitted implementations, making the strategy
 * set closed and exhaustive. This lets callers use {@code switch} expressions without a
 * default branch and prevents external code from inventing half-baked strategies.</p>
 *
 * <ul>
 *   <li>{@code LAST_WRITE_WINS} &mdash; pick the entry with the newest wall-clock timestamp.</li>
 *   <li>{@code MAX_MERGE} &mdash; merge every conflicting vector clock (element-wise max)
 *       and keep the latest value; models convergent replica reconciliation.</li>
 *   <li>{@code MANUAL} &mdash; the caller supplies the resolved value; the store just
 *       collapses the conflict list to that single value.</li>
 * </ul>
 *
 * @author Java Assignments Team
 * @version 4.0
 */
public sealed interface ResolutionStrategy
        permits ResolutionStrategy.LastWriteWins,
                ResolutionStrategy.MaxMerge,
                ResolutionStrategy.Manual {

    /** Keep the entry whose {@code lastWriteMillis} is the largest. */
    record LastWriteWins() implements ResolutionStrategy {
        public static final LastWriteWins INSTANCE = new LastWriteWins();
    }

    /** Merge all conflicting vector clocks to a dominating clock. */
    record MaxMerge() implements ResolutionStrategy {
        public static final MaxMerge INSTANCE = new MaxMerge();
    }

    /** Caller provides the fully-resolved value; collapse the conflict to it. */
    record Manual() implements ResolutionStrategy {
        public static final Manual INSTANCE = new Manual();
    }
}
