package com.example.store;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryManagerTest {

    private static final Gson GSON = new Gson();

    private static MemoryManager<String, String> manager(long maxBytes) {
        return new MemoryManager<>(maxBytes, false, GSON);
    }

    private static long sizeOfOneEntry() {
        return manager(Long.MAX_VALUE).estimateSize("a", "v");
    }

    @Test
    void evictsInExactLruOrderWithConstantTimeVictimPolling() {
        MemoryManager<String, String> m = manager(0);
        m.registerInsert("a", "v", 1);
        m.registerInsert("b", "v", 2);
        m.registerInsert("c", "v", 3);

        List<String> evicted = new ArrayList<>();
        int count = m.enforceLimit(key -> {
            evicted.add(key);
            return true; // deliberately does not unregister: MemoryManager must clean up
        });

        assertEquals(List.of("a", "b", "c"), evicted);
        assertEquals(3, count);
        assertEquals(0, m.getKeyCount());
        assertEquals(0, m.getCurrentSizeBytes());
        assertEquals(0, m.getMaxMemoryBytes());
    }

    @Test
    void touchPromotesToMruWithoutBreakingOrder() {
        long max = 2 * sizeOfOneEntry();
        MemoryManager<String, String> m = manager(max);
        m.registerInsert("a", "v", 1);
        m.registerInsert("b", "v", 2);
        m.registerInsert("c", "v", 3);

        m.touch("a", 10);
        List<String> first = new ArrayList<>();
        assertEquals(1, m.enforceLimit(key -> {
            first.add(key);
            m.unregister(key);
            return true;
        }));
        assertEquals(List.of("b"), first);
        assertEquals(2, m.getKeyCount());
        assertEquals(max, m.getCurrentSizeBytes());

        // Remaining order is c (LRU), a (MRU). Adding d makes c the next victim.
        m.registerInsert("d", "v", 4);
        List<String> second = new ArrayList<>();
        m.enforceLimit(key -> { second.add(key); m.unregister(key); return true; });
        assertEquals(List.of("c"), second);
        assertEquals(2, m.getKeyCount());
        assertEquals(max, m.getCurrentSizeBytes());
    }

    @Test
    void overwritingAnEntryAlsoPromotesItToMru() {
        long max = 2 * sizeOfOneEntry();
        MemoryManager<String, String> m = manager(max);
        m.registerInsert("a", "v", 1);
        m.registerInsert("b", "v", 2);
        m.registerInsert("c", "v", 3);

        m.registerInsert("a", "v", 10);
        List<String> evicted = new ArrayList<>();
        m.enforceLimit(key -> { evicted.add(key); return true; });

        assertEquals(List.of("b"), evicted);
        assertEquals(2, m.getKeyCount());
    }

    @Test
    void deleteAndTouchOfMissingKeyDoNotResurrectAccounting() {
        MemoryManager<String, String> m = manager(Long.MAX_VALUE);
        m.registerInsert("a", "v", 1);
        m.registerInsert("b", "v", 2);

        m.registerDelete("a");
        assertEquals(1, m.getKeyCount());
        assertEquals(sizeOfOneEntry(), m.getCurrentSizeBytes());

        m.touch("missing", 3);
        assertEquals(1, m.getKeyCount());
        assertEquals(0, m.enforceLimit(key -> true));
    }

    @Test
    void highVolumeEvictionPreservesInsertionOrder() {
        int n = 10_000;
        MemoryManager<String, String> m = manager(0);
        for (int i = 0; i < n; i++) {
            m.registerInsert("key" + i, "v", i);
        }
        assertEquals(n, m.getKeyCount());

        List<String> evicted = new ArrayList<>(n);
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            int count = m.enforceLimit(key -> {
                m.unregister(key);
                evicted.add(key);
                return true;
            });
            assertEquals(n, count);
        });

        assertEquals(n, evicted.size());
        assertEquals("key0", evicted.get(0));
        assertEquals("key" + (n - 1), evicted.get(n - 1));
        assertEquals(0, m.getKeyCount());
        assertEquals(0, m.getCurrentSizeBytes());
    }

    @Test
    void concurrentRegisterTouchAndEvictKeepsIndexConsistent() throws Exception {
        int threadCount = 8;
        int perThread = 1_000;
        int total = threadCount * perThread;
        MemoryManager<String, String> m = manager(0);
        Set<String> evicted = ConcurrentHashMap.newKeySet();
        AtomicBoolean workersFinished = new AtomicBoolean(false);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threadCount + 1);

        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            try {
                Future<?> evictor = pool.submit(() -> {
                    start.await();
                    while (!workersFinished.get() || m.getKeyCount() > 0) {
                        m.enforceLimit(key -> evicted.add(key));
                        Thread.onSpinWait();
                    }
                    return null;
                });

                List<Future<?>> workers = new ArrayList<>();
                for (int t = 0; t < threadCount; t++) {
                    final int id = t;
                    workers.add(pool.submit(() -> {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            String key = "k-" + id + "-" + i;
                            m.registerInsert(key, "v", i);
                            m.touch(key, i + 1L);
                            if ((i & 63) == 0) {
                                Thread.yield();
                            }
                        }
                        return null;
                    }));
                }

                start.countDown();
                for (Future<?> worker : workers) {
                    worker.get(20, TimeUnit.SECONDS);
                }
                workersFinished.set(true);
                evictor.get(20, TimeUnit.SECONDS);

                // Final drain is single-threaded and catches any last registration.
                m.enforceLimit(key -> evicted.add(key));
                assertEquals(total, evicted.size());
                assertEquals(0, m.getKeyCount());
                assertEquals(0, m.getCurrentSizeBytes());
            } finally {
                workersFinished.set(true);
                pool.shutdownNow();
            }
        });
    }

    @Test
    void accountingAccessorsAndPressureArePreserved() {
        long entrySize = sizeOfOneEntry();
        long max = entrySize * 5;
        MemoryManager<String, String> m = manager(max);
        m.registerInsert("a", "v", 1);
        m.registerInsert("b", "v", 2);

        assertEquals(max, m.getMaxMemoryBytes());
        assertEquals(2 * entrySize, m.getCurrentSizeBytes());
        assertEquals(m.getEstimatedUsedBytes(), m.getCurrentSizeBytes());
        assertEquals(2, m.getKeyCount());
        assertTrue(m.getMemoryPressure() > 0.0);
        assertEquals(0, m.enforceLimit(key -> true));
    }
}