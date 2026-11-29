package com.example.store;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A {@code VectorClock} is the fundamental causality-tracking primitive used in
 * eventually-consistent distributed systems (DynamoDB, Cassandra, Riak).
 *
 * <h2>Why vector clocks?</h2>
 * <p>In a single-writer system a simple {@code long version} is enough. But in a
 * <em>multi-writer</em> system (multiple "nodes" / threads writing the same key) we
 * must answer <strong>causality</strong> questions:</p>
 * <ul>
 *   <li>Did write B happen <em>after</em> write A? &rarr; we can safely overwrite A.</li>
 *   <li>Did write B happen <em>concurrently</em> with A, on a different node? &rarr; CONFLICT.</li>
 * </ul>
 *
 * A vector clock associates every node with a monotonically increasing counter:
 * {@code Map<nodeId, counter>}. Comparing two clocks yields a "happens-before"
 * relationship that lets us distinguish "newer" from "conflicting".
 *
 * <h2>Comparison semantics</h2>
 * <pre>
 *   clockA = {A:2, B:1}
 *   clockB = {A:2, B:1}   -> equal                (compare == 0)
 *   clockC = {A:3, B:1}   -> C dominates A        (compare == 1, C is newer)
 *   clockD = {A:2, B:2}   -> concurrent with A    (compare == 0, but NOT equal)
 * </pre>
 * Note: a <em>concurrent</em> relationship returns {@code 0}, but {@link #equals(Object)}
 * returns {@code false}. Use {@link #compare(VectorClock)} to detect conflicts and
 * {@link #equals(Object)} to detect exact equality.
 *
 * @author Java Assignments Team
 * @version 4.0
 */
public class VectorClock {

    /**
     * nodeId -&gt; monotonically increasing logical counter.
     * Uses {@link ConcurrentHashMap} so {@link #increment(String)} may be called
     * safely from multiple threads (it returns a NEW immutable copy though, so callers
     * must swap references).
     */
    private final Map<String, Long> clock;

    /**
     * Creates an empty vector clock (no events recorded on any node).
     */
    public VectorClock() {
        this.clock = new ConcurrentHashMap<>();
    }

    /**
     * Creates a vector clock from an existing map. The supplied map is copied so the
     * new clock is independent of the caller's map.
     *
     * @param initial the initial per-node counters (must not be null)
     */
    public VectorClock(Map<String, Long> initial) {
        this.clock = new ConcurrentHashMap<>(initial);
    }

    /**
     * Records an event on the given node, returning a <strong>new</strong> vector clock.
     * Immutability is important: vector clocks are shared across entries and must never
     * be mutated in place (otherwise concurrent readers would observe torn state).
     *
     * @param nodeId the node (or thread id) recording the event
     * @return a new VectorClock with {@code nodeId}'s counter incremented by 1
     */
    public VectorClock increment(String nodeId) {
        Map<String, Long> copy = new ConcurrentHashMap<>(this.clock);
        copy.merge(nodeId, 1L, Long::sum);
        return new VectorClock(copy);
    }

    /**
     * @param nodeId the node to query
     * @return the logical counter for {@code nodeId}, or 0 if never recorded
     */
    public long getCounter(String nodeId) {
        return clock.getOrDefault(nodeId, 0L);
    }

    /**
     * @return an immutable snapshot of the underlying clock map
     */
    public Map<String, Long> getClock() {
        return Map.copyOf(clock);
    }

    /**
     * Merges this clock with another, producing a clock whose counters are the
     * element-wise maximum. This is the standard "merge replicas" operation used by
     * {@code MAX_MERGE} conflict resolution: the merged clock dominates (or equals)
     * both inputs.
     *
     * @param other the clock to merge with (must not be null)
     * @return a new VectorClock representing the merge
     */
    public VectorClock merge(VectorClock other) {
        Map<String, Long> merged = new ConcurrentHashMap<>(this.clock);
        for (Map.Entry<String, Long> e : other.clock.entrySet()) {
            merged.merge(e.getKey(), e.getValue(), Math::max);
        }
        return new VectorClock(merged);
    }

    /**
     * Compares this clock with another to determine causality.
     *
     * @param other the other clock (must not be null)
     * @return {@code 1} if this strictly dominates {@code other} (this is newer),
     *         {@code -1} if {@code other} strictly dominates this (other is newer),
     *         {@code 0} if the clocks are equal OR concurrent (conflict)
     */
    public int compare(VectorClock other) {
        boolean thisGreater = false;
        boolean otherGreater = false;

        Set<String> nodes = new HashSet<>(this.clock.keySet());
        nodes.addAll(other.clock.keySet());

        for (String node : nodes) {
            long thisVal = this.clock.getOrDefault(node, 0L);
            long otherVal = other.clock.getOrDefault(node, 0L);
            if (thisVal > otherVal) {
                thisGreater = true;
            } else if (otherVal > thisVal) {
                otherGreater = true;
            }
        }

        if (thisGreater && !otherGreater) {
            return 1;   // this strictly dominates -> this is newer
        }
        if (otherGreater && !thisGreater) {
            return -1;  // other strictly dominates -> other is newer
        }
        return 0;       // equal or concurrent
    }

    /**
     * @param other the other clock (must not be null)
     * @return {@code true} when this clock is strictly newer than {@code other}
     *         (every component is at least as large and at least one is larger)
     */
    public boolean dominates(VectorClock other) {
        return compare(other) > 0;
    }

    /**
     * @param other the other clock (must not be null)
     * @return {@code true} when neither clock dominates the other and they are not equal
     */
    public boolean isConcurrent(VectorClock other) {
        return compare(other) == 0 && !equals(other);
    }

    /**
     * @param other the other clock (must not be null)
     * @return true if the two clocks are byte-for-byte equal
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof VectorClock)) {
            return false;
        }
        return this.clock.equals(((VectorClock) other).clock);
    }

    @Override
    public int hashCode() {
        return clock.hashCode();
    }

    @Override
    public String toString() {
        return clock.toString();
    }
}
