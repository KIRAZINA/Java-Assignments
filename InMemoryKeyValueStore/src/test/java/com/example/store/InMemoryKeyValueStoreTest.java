package com.example.store;

import com.google.gson.JsonPrimitive;
import com.google.gson.reflect.TypeToken;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.NullSource;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static java.util.concurrent.TimeUnit.*;

/**
 * Comprehensive test suite for {@link InMemoryKeyValueStore}, covering basic CRUD, TTL,
 * persistence, concurrency, and the new distributed-systems / memory / observability features.
 */
public class InMemoryKeyValueStoreTest {

    /** Simple POJO used to demonstrate the type-erasure guard for complex generic values. */
    static class User {
        String name;
        int age;
        User() {}
        User(String name, int age) { this.name = name; this.age = age; }
    }

    private InMemoryKeyValueStore<String, Integer> store;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        store = new InMemoryKeyValueStore<>();
    }

    @AfterEach
    void tearDown() {
        store.stopAutoSnapshot();
        store.stopCleaner();
        store.shutdown();
    }

    // ==================== Basic CRUD Tests ====================

    @Test
    void testBasicCRUD() {
        store.put("key1", 100);
        assertEquals(100, store.get("key1"));
        assertTrue(store.containsKey("key1"));
        assertEquals(1, store.size());

        store.put("key1", 200);
        assertEquals(200, store.get("key1"));

        assertTrue(store.remove("key1"));
        assertNull(store.get("key1"));
        assertFalse(store.containsKey("key1"));
        assertEquals(0, store.size());
    }

    @Test
    void testPutReturnsPreviousValue() {
        assertNull(store.put("key1", 100));
        assertEquals(100, store.put("key1", 200));
        assertEquals(200, store.get("key1"));
    }

    @Test
    void testNullKeyThrowsException() {
        assertThrows(IllegalArgumentException.class, () -> store.put(null, 100));
    }

    @Test
    void testNullValueThrowsException() {
        assertThrows(IllegalArgumentException.class, () -> store.put("key1", null));
    }

    @Test
    void testPutIfAbsentNullKeyThrowsException() {
        assertThrows(IllegalArgumentException.class, () -> store.putIfAbsent(null, 100));
    }

    @Test
    void testPutIfAbsentNullValueThrowsException() {
        assertThrows(IllegalArgumentException.class, () -> store.putIfAbsent("key1", null));
    }

    @Test
    void testComputeIfAbsentNullKeyThrowsException() {
        assertThrows(IllegalArgumentException.class, () -> store.computeIfAbsent(null, k -> 100));
    }

    @Test
    void testGetOrDefault() {
        store.put("key1", 100);
        assertEquals(100, store.getOrDefault("key1", 0));
        assertEquals(0, store.getOrDefault("nonexistent", 0));
    }

    @Test
    void testPutIfAbsent() {
        assertNull(store.putIfAbsent("key1", 100));
        assertEquals(100, store.get("key1"));
        assertEquals(100, store.putIfAbsent("key1", 200));
        assertEquals(100, store.get("key1"));
    }

    @Test
    void testComputeIfAbsent() {
        java.util.concurrent.atomic.AtomicInteger callCount = new java.util.concurrent.atomic.AtomicInteger(0);

        Integer result = store.computeIfAbsent("key1", k -> {
            callCount.incrementAndGet();
            return 100;
        });

        assertEquals(100, result);
        assertEquals(1, callCount.get());

        result = store.computeIfAbsent("key1", k -> {
            callCount.incrementAndGet();
            return 200;
        });

        assertEquals(100, result);
        assertEquals(1, callCount.get());
    }

    @Test
    void testKeySet() {
        store.put("key1", 1);
        store.put("key2", 2);
        store.put("key3", 3);

        Set<String> keys = store.keySet();
        assertEquals(3, keys.size());
        assertTrue(keys.contains("key1"));
        assertTrue(keys.contains("key2"));
        assertTrue(keys.contains("key3"));
        assertThrows(UnsupportedOperationException.class, () -> keys.add("key4"));
    }

    @Test
    void testIsEmpty() {
        assertTrue(store.isEmpty());
        store.put("key1", 1);
        assertFalse(store.isEmpty());
        store.remove("key1");
        assertTrue(store.isEmpty());
    }

    // ==================== Concurrency Tests ====================

    @Test
    void testConcurrency() throws InterruptedException {
        int threadCount = 10;
        int operationsPerThread = 1000;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            final int threadId = i;
            executor.submit(() -> {
                try {
                    for (int j = 0; j < operationsPerThread; j++) {
                        store.put("thread-" + threadId + "-key-" + j, j);
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS));
        assertEquals(threadCount * operationsPerThread, store.size());
        executor.shutdown();
    }

    @Test
    void testConcurrentGetAndPut() throws InterruptedException {
        int threadCount = 20;
        int operationsPerThread = 500;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threadCount);

        for (int i = 0; i < 100; i++) {
            store.put("initial-key-" + i, i);
        }

        for (int i = 0; i < threadCount; i++) {
            final int threadId = i;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    for (int j = 0; j < operationsPerThread; j++) {
                        if (j % 2 == 0) {
                            store.put("thread-" + threadId + "-key-" + j, j);
                        } else {
                            store.get("initial-key-" + (j % 100));
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    endLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(endLatch.await(15, TimeUnit.SECONDS));
        executor.shutdown();
    }

    @Test
    void testConcurrentComputeIfAbsent() throws InterruptedException {
        int threadCount = 10;
        java.util.concurrent.atomic.AtomicInteger computeCount = new java.util.concurrent.atomic.AtomicInteger(0);
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    store.computeIfAbsent("shared-key", k -> {
                        computeCount.incrementAndGet();
                        return 42;
                    });
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    endLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(endLatch.await(5, TimeUnit.SECONDS));
        assertEquals(42, store.get("shared-key"));
        assertTrue(computeCount.get() >= 1);
        executor.shutdown();
    }

    // ==================== Persistence Tests ====================

    @Test
    void testPersistence() throws StorePersistenceException {
        InMemoryKeyValueStore<String, String> stringStore = new InMemoryKeyValueStore<>();
        stringStore.put("key1", "value1");
        stringStore.put("key2", "value2");
        String filePath = tempDir.resolve("store.json").toString();

        stringStore.saveToFile(filePath);

        InMemoryKeyValueStore<String, String> newStore = new InMemoryKeyValueStore<>();
        newStore.loadFromFile(filePath);

        assertEquals(2, newStore.size());
        assertEquals("value1", newStore.get("key1"));
        assertEquals("value2", newStore.get("key2"));
    }

    @Test
    void testPersistenceWithEmptyString() throws StorePersistenceException {
        InMemoryKeyValueStore<String, String> stringStore = new InMemoryKeyValueStore<>();
        stringStore.put("key1", "value1");
        stringStore.put("key2", "");
        String filePath = tempDir.resolve("store_with_empty.json").toString();

        stringStore.saveToFile(filePath);

        InMemoryKeyValueStore<String, String> newStore = new InMemoryKeyValueStore<>();
        newStore.loadFromFile(filePath);

        assertEquals(2, newStore.size());
        assertEquals("value1", newStore.get("key1"));
        assertEquals("", newStore.get("key2"));
        assertTrue(newStore.containsKey("key2"));
    }

    @Test
    void testLoadWithMerge() throws StorePersistenceException {
        InMemoryKeyValueStore<String, String> mergeStore = new InMemoryKeyValueStore<>();
        mergeStore.put("existing", "1");
        mergeStore.put("toOverwrite", "10");

        String filePath = tempDir.resolve("merge_test.json").toString();
        InMemoryKeyValueStore<String, String> fileStore = new InMemoryKeyValueStore<>();
        fileStore.put("newKey", "100");
        fileStore.put("toOverwrite", "200");
        fileStore.saveToFile(filePath);

        mergeStore.loadFromFile(filePath, true);

        assertEquals(3, mergeStore.size());
        assertEquals("1", mergeStore.get("existing"));
        assertEquals("100", mergeStore.get("newKey"));
        assertEquals("200", mergeStore.get("toOverwrite"));
    }

    @Test
    void testLoadWithoutMerge() throws StorePersistenceException {
        InMemoryKeyValueStore<String, String> noMergeStore = new InMemoryKeyValueStore<>();
        noMergeStore.put("existing", "1");

        String filePath = tempDir.resolve("no_merge_test.json").toString();
        InMemoryKeyValueStore<String, String> fileStore = new InMemoryKeyValueStore<>();
        fileStore.put("newKey", "100");
        fileStore.saveToFile(filePath);

        noMergeStore.loadFromFile(filePath, false);

        assertEquals(1, noMergeStore.size());
        assertNull(noMergeStore.get("existing"));
        assertEquals("100", noMergeStore.get("newKey"));
    }

    @Test
    void testLoadNonExistentFile() {
        assertDoesNotThrow(() -> store.loadFromFile("non_existent_file.json"));
        assertEquals(0, store.size());
    }

    @Test
    void testLoadCorruptedJsonFile() throws IOException {
        String filePath = tempDir.resolve("corrupted.json").toString();
        try (FileWriter writer = new FileWriter(filePath)) {
            writer.write("{ this is not valid json }");
        }
        assertThrows(StorePersistenceException.class, () -> store.loadFromFile(filePath));
    }

    @Test
    void testLoadInvalidJsonStructure() throws IOException {
        String filePath = tempDir.resolve("invalid_structure.json").toString();
        try (FileWriter writer = new FileWriter(filePath)) {
            writer.write("\"not a map\"");
        }
        assertThrows(StorePersistenceException.class, () -> store.loadFromFile(filePath));
    }

    // ==================== Auto-Snapshot Tests ====================

    @Test
    void testAutoSnapshot() throws StorePersistenceException {
        String filePath = tempDir.resolve("snapshot.json").toString();
        InMemoryKeyValueStore<String, String> snapshotStore = new InMemoryKeyValueStore<>();
        snapshotStore.put("key1", "initial");

        snapshotStore.startAutoSnapshot(filePath, 1);

        await().atMost(3, SECONDS)
                .until(() -> new File(filePath).exists());

        InMemoryKeyValueStore<String, String> newStore = new InMemoryKeyValueStore<>();
        newStore.loadFromFile(filePath);
        assertEquals("initial", newStore.get("key1"));

        snapshotStore.put("key2", "updated");

        await().atMost(3, SECONDS)
                .untilAsserted(() -> {
                    InMemoryKeyValueStore<String, String> verifyStore = new InMemoryKeyValueStore<>();
                    verifyStore.loadFromFile(filePath);
                    assertEquals("updated", verifyStore.get("key2"));
                });

        snapshotStore.stopAutoSnapshot();
    }

    @Test
    void testDoubleStartAutoSnapshot() throws StorePersistenceException {
        String filePath1 = tempDir.resolve("snapshot1.json").toString();
        String filePath2 = tempDir.resolve("snapshot2.json").toString();

        InMemoryKeyValueStore<String, String> snapshotStore = new InMemoryKeyValueStore<>();
        snapshotStore.put("key1", "value1");
        snapshotStore.startAutoSnapshot(filePath1, 1);
        assertTrue(snapshotStore.isAutoSnapshotRunning());

        snapshotStore.put("key2", "value2");
        snapshotStore.startAutoSnapshot(filePath2, 1);
        assertTrue(snapshotStore.isAutoSnapshotRunning());

        await().atMost(3, SECONDS)
                .until(() -> new File(filePath2).exists());

        InMemoryKeyValueStore<String, String> verifyStore = new InMemoryKeyValueStore<>();
        verifyStore.loadFromFile(filePath2);
        assertEquals("value1", verifyStore.get("key1"));
        assertEquals("value2", verifyStore.get("key2"));

        snapshotStore.stopAutoSnapshot();
        assertFalse(snapshotStore.isAutoSnapshotRunning());
    }

    @Test
    void testStartAutoSnapshotWithInvalidInterval() {
        assertThrows(IllegalArgumentException.class, () -> store.startAutoSnapshot("test.json", 0));
        assertThrows(IllegalArgumentException.class, () -> store.startAutoSnapshot("test.json", -1));
    }

    @Test
    void testStopAutoSnapshotWhenNotRunning() {
        assertDoesNotThrow(() -> store.stopAutoSnapshot());
        assertFalse(store.isAutoSnapshotRunning());
    }

    // ==================== Clear and Remove Tests ====================

    @Test
    void testClear() {
        store.put("key1", 1);
        store.put("key2", 2);
        store.clear();
        assertEquals(0, store.size());
        assertTrue(store.isEmpty());
    }

    @Test
    void testContainsExistentKey() {
        store.put("a", 1);
        assertTrue(store.containsKey("a"));
    }

    @Test
    void testContainsNonExistentKey() {
        assertFalse(store.containsKey("b"));
    }

    @Test
    void testRemoveNonExistentKey() {
        assertFalse(store.remove("ghost"));
    }

    // ==================== Parameterized Tests ====================

    @ParameterizedTest
    @ValueSource(ints = {1, 100, Integer.MAX_VALUE, Integer.MIN_VALUE})
    void testPutDifferentIntegerValues(int value) {
        store.put("key", value);
        assertEquals(value, store.get("key"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a", "longer string with spaces", "special!@#$%^&*()chars"})
    void testPutDifferentStringKeys(String key) {
        InMemoryKeyValueStore<String, Integer> stringKeyStore = new InMemoryKeyValueStore<>();
        stringKeyStore.put(key, 42);
        assertEquals(42, stringKeyStore.get(key));
    }

    // ==================== Edge Cases ====================

    @Test
    void testLargeNumberOfEntries() {
        int count = 10000;
        for (int i = 0; i < count; i++) {
            store.put("key" + i, i);
        }
        assertEquals(count, store.size());
        assertEquals(5000, store.get("key5000"));
        assertEquals(9999, store.get("key9999"));
        assertEquals(0, store.get("key0"));
    }

    @Test
    void testOverwriteValue() {
        store.put("key", 1);
        assertEquals(1, store.get("key"));
        store.put("key", 2);
        assertEquals(2, store.get("key"));
        store.put("key", 3);
        assertEquals(3, store.get("key"));
    }

    @Test
    void testKeySetSnapshotIsImmutable() {
        store.put("key1", 1);
        store.put("key2", 2);
        Set<String> keys = store.keySet();
        assertEquals(2, keys.size());
        store.put("key3", 3);
        assertEquals(2, keys.size());
        assertFalse(keys.contains("key3"));
    }

    // ==================== Production-Grade Tests ====================

    @Test
    void testGetOptional() {
        store.put("key1", 100);
        assertTrue(store.getOptional("key1").isPresent());
        assertEquals(100, store.getOptional("key1").get());
        assertFalse(store.getOptional("nonexistent").isPresent());
    }

    @Test
    void testComputeIfPresent() {
        store.put("key1", 100);
        Integer result = store.computeIfPresent("key1", (k, v) -> v * 2);
        assertEquals(200, result);
        assertEquals(200, store.get("key1"));

        result = store.computeIfPresent("nonexistent", (k, v) -> v * 2);
        assertNull(result);
        assertFalse(store.containsKey("nonexistent"));

        result = store.computeIfPresent("key1", (k, v) -> null);
        assertNull(result);
        assertFalse(store.containsKey("key1"));
    }

    @Test
    void testGetOrDefaultRejectsNull() {
        store.put("key1", 100);
        assertThrows(IllegalArgumentException.class, () -> store.getOrDefault("key1", null));
    }

    @Test
    void testLoadFromFileRejectsNullValues() throws IOException {
        String filePath = tempDir.resolve("null_values.json").toString();
        try (FileWriter writer = new FileWriter(filePath)) {
            writer.write("{\"key1\": null, \"key2\": 100}");
        }
        assertThrows(StorePersistenceException.class, () -> store.loadFromFile(filePath));
    }

    @Test
    void testComputeIfPresentConcurrent() throws InterruptedException {
        int threadCount = 10;
        store.put("counter", 0);
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    store.computeIfPresent("counter", (k, v) -> v + 1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    endLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(endLatch.await(5, TimeUnit.SECONDS));
        assertEquals(threadCount, store.get("counter"));
        executor.shutdown();
    }

    @Test
    void testTypeTokenConstructor() {
        TypeToken<Map<String, List<InMemoryKeyValueStore.Entry<String>>>> typeToken =
                new TypeToken<>() {};
        InMemoryKeyValueStore<String, String> typedStore =
                new InMemoryKeyValueStore<>(typeToken);

        typedStore.put("key1", "value1");
        assertEquals("value1", typedStore.get("key1"));
    }

    @Test
    void testKeySetIsUnmodifiable() {
        store.put("key1", 1);
        Set<String> keys = store.keySet();
        assertThrows(UnsupportedOperationException.class, () -> keys.add("key2"));
        assertThrows(UnsupportedOperationException.class, () -> keys.remove("key1"));
        assertThrows(UnsupportedOperationException.class, () -> keys.clear());
    }

    // ==================== TTL Tests ====================

    @Test
    void testPutWithTTL() {
        store.put("key1", 100, 10);
        assertTrue(store.containsKey("key1"));
        assertEquals(100, store.get("key1"));
        assertTrue(store.hasTTL("key1"));
        assertTrue(store.getRemainingTTL("key1") > 0);
        assertTrue(store.getRemainingTTL("key1") <= 10);
    }

    @Test
    void testPutWithoutTTL() {
        store.put("key1", 100);
        assertTrue(store.containsKey("key1"));
        assertEquals(100, store.get("key1"));
        assertFalse(store.hasTTL("key1"));
        assertEquals(-1, store.getRemainingTTL("key1"));
    }

    @Test
    void testEntryExpires() throws InterruptedException {
        store.put("key1", 100, 1);
        assertTrue(store.containsKey("key1"));
        assertEquals(100, store.get("key1"));
        Thread.sleep(1100);
        assertFalse(store.containsKey("key1"));
        assertNull(store.get("key1"));
        assertEquals(-1, store.getRemainingTTL("key1"));
    }

    @Test
    void testGetRemovesExpiredEntry() throws InterruptedException {
        store.put("key1", 100, 1);
        assertEquals(1, store.size());
        Thread.sleep(1100);
        assertNull(store.get("key1"));
        assertEquals(0, store.size());
    }

    @Test
    void testDefaultTTL() {
        store.setDefaultTTL(10);
        assertEquals(10, store.getDefaultTTL());
        store.put("key1", 100);
        assertTrue(store.hasTTL("key1"));
        assertTrue(store.getRemainingTTL("key1") > 0);
        assertTrue(store.getRemainingTTL("key1") <= 10);

        store.setDefaultTTL(-1);
        store.put("key2", 200);
        assertFalse(store.hasTTL("key2"));
        assertEquals(-1, store.getRemainingTTL("key2"));
    }

    @Test
    void testPutIfAbsentWithTTL() throws InterruptedException {
        assertNull(store.putIfAbsent("key1", 100, 2));
        assertEquals(100, store.get("key1"));
        assertTrue(store.hasTTL("key1"));
        assertEquals(100, store.putIfAbsent("key1", 200, 10));
        assertEquals(100, store.get("key1"));
        assertTrue(store.getRemainingTTL("key1") <= 2);

        Thread.sleep(2100);
        assertNull(store.putIfAbsent("key1", 300, 5));
        assertEquals(300, store.get("key1"));
    }

    @Test
    void testComputeIfAbsentWithTTL() {
        java.util.concurrent.atomic.AtomicInteger callCount = new java.util.concurrent.atomic.AtomicInteger(0);
        Integer result = store.computeIfAbsent("key1", k -> {
            callCount.incrementAndGet();
            return 100;
        }, 10);
        assertEquals(100, result);
        assertEquals(1, callCount.get());
        assertTrue(store.hasTTL("key1"));
    }

    @Test
    void testRemoveExpiredManually() throws InterruptedException {
        store.put("key1", 100, 1);
        store.put("key2", 200);
        assertEquals(2, store.size());
        Thread.sleep(1100);
        int removed = store.removeExpired();
        assertEquals(1, removed);
        assertEquals(1, store.size());
        assertEquals(200, store.get("key2"));
    }

    @Test
    void testBackgroundCleaner() throws InterruptedException {
        InMemoryKeyValueStore<String, Integer> ttlStore = new InMemoryKeyValueStore<>(1);
        ttlStore.put("key1", 100, 1);
        ttlStore.put("key2", 200, 1);
        ttlStore.startCleaner();
        assertTrue(ttlStore.isCleanerRunning());
        Thread.sleep(2100);
        assertEquals(0, ttlStore.size());
        ttlStore.stopCleaner();
        assertFalse(ttlStore.isCleanerRunning());
    }

    @Test
    void testSaveToFileExcludesExpired() throws InterruptedException, StorePersistenceException {
        InMemoryKeyValueStore<String, String> ttlStore = new InMemoryKeyValueStore<>();
        ttlStore.put("key1", "100", 1);
        ttlStore.put("key2", "200");
        String filePath = tempDir.resolve("ttl_store.json").toString();
        Thread.sleep(1100);
        ttlStore.saveToFile(filePath);
        InMemoryKeyValueStore<String, String> newStore = new InMemoryKeyValueStore<>();
        newStore.loadFromFile(filePath);
        assertEquals(1, newStore.size());
        assertEquals("200", newStore.get("key2"));
        assertNull(newStore.get("key1"));
    }

    @Test
    void testSaveToFileIncludesExpiredWhenConfigured() throws InterruptedException, StorePersistenceException {
        InMemoryKeyValueStore<String, String> ttlStore = new InMemoryKeyValueStore<>();
        ttlStore.put("key1", "100", 1);
        String filePath = tempDir.resolve("ttl_store_include.json").toString();
        Thread.sleep(1100);
        ttlStore.saveToFile(filePath, false);
        assertTrue(new File(filePath).exists());
    }

    @Test
    void testLoadFromFileFiltersExpired() throws InterruptedException, StorePersistenceException, IOException {
        String filePath = tempDir.resolve("expired_entry.json").toString();
        long pastExpiry = System.currentTimeMillis() - 10000;
        long futureExpiry = System.currentTimeMillis() + 10000;

        String json = String.format(
                "{\"key1\":[{\"value\":\"100\",\"expiresAtEpochMillis\":%d}]," +
                "\"key2\":[{\"value\":\"200\",\"expiresAtEpochMillis\":%d}]}",
                pastExpiry, futureExpiry);

        try (FileWriter writer = new FileWriter(filePath)) {
            writer.write(json);
        }

        InMemoryKeyValueStore<String, String> newStore = new InMemoryKeyValueStore<>();
        newStore.loadFromFile(filePath);

        assertEquals(1, newStore.size());
        assertNull(newStore.get("key1"));
        assertEquals("200", newStore.get("key2"));
    }

    @Test
    void testTTLWithPersistenceRoundTrip() throws StorePersistenceException {
        InMemoryKeyValueStore<String, String> ttlStore = new InMemoryKeyValueStore<>();
        ttlStore.put("key1", "100", 3600);
        ttlStore.put("key2", "200");
        String filePath = tempDir.resolve("ttl_roundtrip.json").toString();
        ttlStore.saveToFile(filePath);

        InMemoryKeyValueStore<String, String> newStore = new InMemoryKeyValueStore<>();
        newStore.loadFromFile(filePath);

        assertEquals(2, newStore.size());
        assertEquals("100", newStore.get("key1"));
        assertEquals("200", newStore.get("key2"));
        assertTrue(newStore.hasTTL("key1"));
        assertFalse(newStore.hasTTL("key2"));
    }

    @Test
    void testConcurrentPutWithTTL() throws InterruptedException {
        int threadCount = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            final int threadId = i;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    store.put("thread-" + threadId, threadId, 10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    endLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(endLatch.await(5, TimeUnit.SECONDS));
        assertEquals(threadCount, store.size());
        for (int i = 0; i < threadCount; i++) {
            assertTrue(store.hasTTL("thread-" + i));
        }
        executor.shutdown();
    }

    @Test
    void testShutdown() {
        store.put("key1", 100);
        store.startAutoSnapshot(tempDir.resolve("snapshot.json").toString(), 60);
        store.startCleaner();
        assertTrue(store.isAutoSnapshotRunning());
        assertTrue(store.isCleanerRunning());
        store.shutdown();
        assertFalse(store.isAutoSnapshotRunning());
        assertFalse(store.isCleanerRunning());
    }

    // ==================== Task 1: Advanced Concurrency ====================

    @Test
    void testOptimisticLocking() {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        s.put("key", "v0");                         // version 1
        assertTrue(s.putIfVersion("key", "v1", 1)); // succeeds -> version 2
        assertFalse(s.putIfVersion("key", "v2", 1));// mismatch (current is 2)
        assertEquals("v1", s.get("key"));
        assertEquals(2, s.getVersion("key"));
    }

    @Test
    void testCompareAndSet() {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        s.put("key", "A");
        assertTrue(s.compareAndSet("key", "A", "B"));  // value matches
        assertFalse(s.compareAndSet("key", "A", "C")); // value is now "B"
        assertEquals("B", s.get("key"));
    }

    @Test
    void testBatchAtomicity() throws InterruptedException {
        int threadCount = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);

        for (int t = 0; t < threadCount; t++) {
            final int tid = t;
            executor.submit(() -> {
                try {
                    Map<String, Integer> batch = new HashMap<>();
                    for (int j = 0; j < 100; j++) {
                        batch.put("k-" + tid + "-" + j, tid * 1000 + j);
                    }
                    store.putAll(batch);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS));
        assertEquals(1000, store.size());
        executor.shutdown();
    }

    @Test
    void testGetAllAndPutAll() {
        Map<String, Integer> batch = new HashMap<>();
        batch.put("a", 1);
        batch.put("b", 2);
        batch.put("c", 3);
        store.putAll(batch);

        Map<String, Integer> all = store.getAll(Set.of("a", "b", "missing"));
        assertEquals(2, all.size());
        assertEquals(1, all.get("a"));
        assertEquals(2, all.get("b"));
        assertFalse(all.containsKey("missing"));
    }

    // ==================== Task 2: Memory Management ====================

    @Test
    void testMemoryPressureEviction() {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>(1024L, false);
        for (int i = 0; i < 100; i++) {
            s.put("key" + i, "x".repeat(100));
        }
        // LRU eviction must have kicked in, keeping pressure under 100%.
        assertTrue(s.getMemoryPressure() < 100.0, "pressure=" + s.getMemoryPressure());
        assertTrue(s.size() < 100, "size=" + s.size());
    }

    @Test
    void testMemoryPressureMetric() {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>(1024L, false);
        for (int i = 0; i < 100; i++) {
            s.put("key" + i, "x".repeat(100));
        }
        Map<String, Long> metrics = s.getMetrics();
        assertTrue(metrics.get("evictions") > 0, "expected some evictions, got " + metrics.get("evictions"));
    }

    @Test
    void testMemoryMetricsAccessors() {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>(1024L * 1024, false);
        s.put("a", "v");
        s.put("b", "v");

        assertEquals(2, s.getKeyCount());
        assertEquals(s.getEstimatedUsedBytes(), s.getCurrentSizeBytes());
        assertTrue(s.getCurrentSizeBytes() > 0);

        s.remove("a");
        assertEquals(1, s.getKeyCount());
    }

    @Test
    void testWeakReferenceEviction() {
        InMemoryKeyValueStore<String, byte[]> s = new InMemoryKeyValueStore<>(100L * 1024 * 1024, true);
        s.put("big", new byte[10_000_000]);
        // The store holds only a WeakReference; with no caller strong reference, GC may reclaim it.
        System.gc();
        await().atMost(10, SECONDS).until(() -> s.get("big") == null);
    }

    // ==================== Task 3: Distributed Systems ====================

    @Test
    void testFreshKeyStartsWithSingleNodeClock() throws InterruptedException {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        Thread writer = new Thread(() -> s.put("key", "value"), "node-1");
        writer.start();
        writer.join();

        assertEquals(Map.of("node-1", 1L), s.getVectorClock("key").getClock());
        assertEquals(1, s.getConflicts("key").size());
    }

    @Test
    void testSequentialCrossNodeWritesMergeClocksWithoutConflict() throws InterruptedException {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();

        Thread a = new Thread(() -> s.put("key", "fromA"), "A");
        a.start();
        a.join();

        // B observes A's write before writing, so B happens-after A rather than concurrently.
        Thread b = new Thread(() -> {
            assertEquals("fromA", s.get("key"));
            s.put("key", "fromB");
        }, "B");
        b.start();
        b.join();

        assertEquals(1, s.getConflicts("key").size(), "sequential writes must collapse to one version");
        assertEquals("fromB", s.get("key"));
        assertEquals(0L, s.getMetrics().get("conflicts"));

        VectorClock clock = s.getVectorClock("key");
        assertEquals(1L, clock.getCounter("A"));
        assertEquals(1L, clock.getCounter("B"));
    }

    @Test
    void testConcurrentBranchesFromSameBaseRetainBothVersions() throws InterruptedException {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        VectorClock base = new VectorClock();

        writeConcurrentBranches(s, "key", "fromA", "fromB", base);

        List<InMemoryKeyValueStore.Entry<String>> versions = s.getConflicts("key");
        assertEquals(2, versions.size(), "branches from the same base clock must conflict");
        assertEquals(1L, s.getMetrics().get("conflicts"));

        VectorClock branchA = versions.stream()
                .filter(e -> "fromA".equals(e.getValue()))
                .findFirst().orElseThrow().getVectorClock();
        VectorClock branchB = versions.stream()
                .filter(e -> "fromB".equals(e.getValue()))
                .findFirst().orElseThrow().getVectorClock();

        assertEquals(1L, branchA.getCounter("A"));
        assertEquals(0L, branchA.getCounter("B"));
        assertEquals(1L, branchB.getCounter("B"));
        assertEquals(0L, branchB.getCounter("A"));
        assertTrue(branchA.isConcurrent(branchB));
    }

    @Test
    void testWriteAfterConflictMergesEveryUnresolvedBranch() throws InterruptedException {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        writeConcurrentBranches(s, "key", "fromA", "fromB", new VectorClock());
        assertEquals(2, s.getConflicts("key").size());

        Thread c = new Thread(() -> s.put("key", "fromC"), "C");
        c.start();
        c.join();

        assertEquals(1, s.getConflicts("key").size(),
                "a new write must merge the element-wise maximum of all unresolved branches");
        assertEquals("fromC", s.get("key"));
        VectorClock clock = s.getVectorClock("key");
        assertEquals(1L, clock.getCounter("A"));
        assertEquals(1L, clock.getCounter("B"));
        assertEquals(1L, clock.getCounter("C"));
    }

    @Test
    void testResolveConflictManual() throws InterruptedException {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        writeConcurrentBranches(s, "key", "fromA", "fromB", new VectorClock());

        assertEquals(2, s.getConflicts("key").size());
        s.resolveConflict("key", "resolved", ResolutionStrategy.Manual.INSTANCE);
        assertEquals(1, s.getConflicts("key").size());
        assertEquals("resolved", s.get("key"));
    }

    @Test
    void testResolveConflictLastWriteWins() throws InterruptedException {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        writeConcurrentBranches(s, "key", "fromA", "fromB", new VectorClock());
        String newest = s.get("key");

        s.resolveConflict("key", "ignored", ResolutionStrategy.LastWriteWins.INSTANCE);

        assertEquals(1, s.getConflicts("key").size());
        assertEquals(newest, s.get("key"));
        assertTrue(s.getVectorClock("key").getCounter("A") >= 1L);
        assertTrue(s.getVectorClock("key").getCounter("B") >= 1L);
    }

    @Test
    void testResolveConflictMaxMerge() throws InterruptedException {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        writeConcurrentBranches(s, "key", "fromA", "fromB", new VectorClock());

        s.resolveConflict("key", "merged", ResolutionStrategy.MaxMerge.INSTANCE);

        assertEquals(1, s.getConflicts("key").size());
        assertEquals("merged", s.get("key"));
        VectorClock resolved = s.getVectorClock("key");
        assertEquals(1L, resolved.getCounter("A"));
        assertEquals(1L, resolved.getCounter("B"));
    }

    private static void writeConcurrentBranches(InMemoryKeyValueStore<String, String> store,
                                                String key, String valueA, String valueB,
                                                VectorClock base) throws InterruptedException {
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        Thread a = new Thread(() -> {
            try {
                start.await();
                store.put(key, valueA, 0, base);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        }, "A");
        Thread b = new Thread(() -> {
            try {
                start.await();
                store.put(key, valueB, 0, base);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        }, "B");
        a.start();
        b.start();
        start.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        a.join();
        b.join();
    }

    @Test
    void testReplicateToDoesNotThrow() {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        s.put("key", "value");
        assertDoesNotThrow(() -> s.replicateTo("key", "value", "node-2"));
        s.shutdown();
    }

    // ==================== Task 4: Observability ====================

    @Test
    void testSlowQueryLogging() {
        InMemoryKeyValueStore<String, String> s = new InMemoryKeyValueStore<>();
        Logger logger = Logger.getLogger(InMemoryKeyValueStore.class.getName());
        java.util.List<LogRecord> records = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() throws SecurityException {}
        };
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            s.registerTypeAdapter(String.class, (com.google.gson.JsonSerializer<String>)
                    (src, typeOfSrc, context) -> {
                        try {
                            Thread.sleep(20); // simulate a slow custom serializer
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return new JsonPrimitive(src);
                    });

            s.put("key", "value"); // put serializes the value for sizing -> > 10ms

            boolean warned = records.stream().anyMatch(r ->
                    r.getLevel() == Level.WARNING && r.getMessage().contains("SLOW OPERATION"));
            assertTrue(warned, "Expected a slow-operation WARNING to be logged");
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    void testMetricsCounters() {
        InMemoryKeyValueStore<String, Integer> s = new InMemoryKeyValueStore<>();
        s.put("a", 1);
        s.put("b", 2);
        s.get("a");
        s.get("missing");
        s.remove("b");

        Map<String, Long> m = s.getMetrics();
        assertTrue(m.get("puts") >= 2);
        assertTrue(m.get("gets") >= 2);
        assertTrue(m.get("deletes") >= 1);
    }

    // ==================== Task 5: Type Erasure ====================

    @Test
    void testTypeErasureRequiresTypeToken() {
        assertThrows(IllegalArgumentException.class,
                () -> new InMemoryKeyValueStore<String, List<User>>(List.class));
    }

    @Test
    void testSimpleTypeDoesNotRequireTypeToken() {
        assertDoesNotThrow(() -> new InMemoryKeyValueStore<String, String>(String.class));
    }

    @Test
    void testTypeMismatchDetectionOnLoad() throws StorePersistenceException, IOException {
        // Store typed as User values, but feed it JSON whose value is a plain number (not a User object)
        // -> deserialization/validation failure must surface as StorePersistenceException.
        TypeToken<Map<String, List<InMemoryKeyValueStore.Entry<User>>>> token = new TypeToken<>() {};
        InMemoryKeyValueStore<String, User> s = new InMemoryKeyValueStore<>(token);
        String filePath = tempDir.resolve("mismatch.json").toString();
        try (FileWriter writer = new FileWriter(filePath)) {
            writer.write("{\"key1\":[{\"value\":12345}]}");
        }
        assertThrows(StorePersistenceException.class, () -> s.loadFromFile(filePath));
    }
}
