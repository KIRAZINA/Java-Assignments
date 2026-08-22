package com.example.store;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lightweight, lock-free operation metrics for the key-value store.
 *
 * <h2>Why {@link LongAdder}?</h2>
 * <p>{@link LongAdder} is designed for high-contention counters: instead of a single
 * {@code volatile long} (which would cause every increment to contend on the same
 * cache line), it maintains a set of striped counters and sums them on read. This keeps
 * hot write paths (get/put) essentially contention-free even with dozens of threads.</p>
 *
 * <h2>Slow operations</h2>
 * <p>Any public operation that takes longer than {@link #slowOperationThresholdMs} is
 * counted in {@code slowOperations} and the caller is expected to log it (the store
 * does this in {@link InMemoryKeyValueStore}). We deliberately keep the threshold
 * configurable so tests can lower it.</p>
 *
 * @author Java Assignments Team
 * @version 4.0
 */
public class StoreMetrics {

    private final LongAdder gets = new LongAdder();
    private final LongAdder puts = new LongAdder();
    private final LongAdder deletes = new LongAdder();
    private final LongAdder evictions = new LongAdder();
    private final LongAdder conflicts = new LongAdder();
    private final LongAdder slowOperations = new LongAdder();

    /** Threshold (ms) above which an operation is considered "slow". Configurable. */
    private volatile long slowOperationThresholdMs = 10L;

    /**
     * Records the duration of an operation and (if it exceeds the threshold) bumps the
     * slow-operation counter. The actual WARNING log is emitted by the store; this method
     * only maintains the metric so that metrics stay decoupled from logging.
     *
     * @param elapsedNanos nanoseconds the operation took
     */
    public void recordDuration(long elapsedNanos) {
        long ms = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        if (ms > slowOperationThresholdMs) {
            slowOperations.increment();
        }
    }

    public void incrementGets()      { gets.increment(); }
    public void incrementPuts()      { puts.increment(); }
    public void incrementDeletes()   { deletes.increment(); }
    public void incrementEvictions(){ evictions.increment(); }
    public void incrementConflicts(){ conflicts.increment(); }
    public void incrementSlowOps()   { slowOperations.increment(); }

    public long getSlowOperationThresholdMs() {
        return slowOperationThresholdMs;
    }

    public void setSlowOperationThresholdMs(long millis) {
        this.slowOperationThresholdMs = Math.max(1L, millis);
    }

    /**
     * @return an immutable, ordered summary of all counters keyed by descriptive names
     */
    public Map<String, Long> getMetrics() {
        Map<String, Long> summary = new LinkedHashMap<>();
        summary.put("gets",        gets.sum());
        summary.put("puts",        puts.sum());
        summary.put("deletes",     deletes.sum());
        summary.put("evictions",   evictions.sum());
        summary.put("conflicts",   conflicts.sum());
        summary.put("slowOps",     slowOperations.sum());
        return summary;
    }

    /** Resets all counters (primarily useful for tests). */
    public void reset() {
        gets.reset();
        puts.reset();
        deletes.reset();
        evictions.reset();
        conflicts.reset();
        slowOperations.reset();
    }
}
