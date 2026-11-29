package com.example.store;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the causality primitive used by the multi-version store.
 */
class VectorClockTest {

    @Test
    void incrementTracksNodeCounter() {
        VectorClock clock = new VectorClock();

        assertEquals(0L, clock.getCounter("A"));
        assertEquals(1L, clock.increment("A").getCounter("A"));
        assertEquals(2L, clock.increment("A").increment("A").getCounter("A"));
        assertEquals(1L, clock.increment("B").getCounter("B"));
    }

    @Test
    void incrementReturnsAnIndependentClock() {
        VectorClock original = new VectorClock(Map.of("A", 2L));

        VectorClock advanced = original.increment("A");

        assertEquals(2L, original.getCounter("A"));
        assertEquals(3L, advanced.getCounter("A"));
        assertNotEquals(original, advanced);
    }

    @Test
    void mergeUsesElementWiseMaximum() {
        VectorClock left = new VectorClock(Map.of("A", 3L, "B", 1L));
        VectorClock right = new VectorClock(Map.of("A", 2L, "B", 4L, "C", 1L));

        VectorClock merged = left.merge(right);

        assertEquals(Map.of("A", 3L, "B", 4L, "C", 1L), merged.getClock());
        assertEquals(Map.of("A", 3L, "B", 1L), left.getClock());
        assertEquals(Map.of("A", 2L, "B", 4L, "C", 1L), right.getClock());
    }

    @Test
    void mergeOfEmptyClockReturnsOtherClock() {
        VectorClock clock = new VectorClock(Map.of("A", 2L));

        assertEquals(clock, new VectorClock().merge(clock));
        assertEquals(clock, clock.merge(new VectorClock()));
    }

    @Test
    void compareDetectsHappensBeforeAndAfter() {
        VectorClock older = new VectorClock(Map.of("A", 2L));
        VectorClock newer = new VectorClock(Map.of("A", 2L, "B", 1L));

        assertEquals(-1, older.compare(newer));
        assertEquals(1, newer.compare(older));
    }

    @Test
    void compareDetectsEquality() {
        VectorClock left = new VectorClock(Map.of("A", 2L, "B", 1L));
        VectorClock right = new VectorClock(Map.of("B", 1L, "A", 2L));

        assertEquals(0, left.compare(right));
        assertEquals(left, right);
        assertEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void compareDetectsConcurrentBranches() {
        VectorClock branchA = new VectorClock(Map.of("A", 2L, "B", 1L));
        VectorClock branchB = new VectorClock(Map.of("A", 1L, "B", 2L));

        assertEquals(0, branchA.compare(branchB));
        assertNotEquals(branchA, branchB);
        assertTrue(branchA.isConcurrent(branchB));
        assertTrue(branchB.isConcurrent(branchA));
        assertFalse(branchA.dominates(branchB));
        assertFalse(branchB.dominates(branchA));
    }

    @Test
    void dominatesAndConcurrentPredicatesAreConsistentWithCompare() {
        VectorClock older = new VectorClock(Map.of("A", 1L));
        VectorClock newer = new VectorClock(Map.of("A", 2L));

        assertTrue(newer.dominates(older));
        assertFalse(older.dominates(newer));
        assertFalse(older.isConcurrent(newer));
        assertFalse(newer.isConcurrent(newer));
        assertFalse(new VectorClock().isConcurrent(new VectorClock()));
    }

    @Test
    void emptyClockHasNoCounters() {
        VectorClock empty = new VectorClock();

        assertTrue(empty.getClock().isEmpty());
        assertEquals(0L, empty.getCounter("A"));
        assertEquals(0, empty.compare(new VectorClock()));
        assertEquals(empty, new VectorClock());
    }
}