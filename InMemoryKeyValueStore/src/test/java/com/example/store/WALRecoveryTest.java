package com.example.store;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Crash-recovery tests for the append-only {@link StoreWAL}.
 *
 * <p>Each test writes through a store, closes the WAL channel without a JSON snapshot,
 * and opens a fresh store over the same file. This simulates a process restart rather than
 * a graceful snapshot/reload cycle, which is the failure mode the WAL exists to survive.</p>
 */
class WALRecoveryTest {

    @TempDir
    Path tempDir;

    @Test
    void recordsAllModifyingOperationTypes() throws Exception {
        Path wal = tempDir.resolve("operations.wal");
        InMemoryKeyValueStore<String, String> store = new InMemoryKeyValueStore<>();
        store.enableWAL(wal);

        store.put("kept", "v1");
        store.put("removed", "v2");
        store.remove("removed");
        store.put("resolved", "old");
        store.resolveConflict("resolved", "new", ResolutionStrategy.Manual.INSTANCE);
        store.clear();

        List<StoreWAL.Record> records = readRecords(wal);
        Set<StoreWAL.Operation> operations = new HashSet<>();
        for (StoreWAL.Record record : records) {
            operations.add(record.operation());
        }
        assertTrue(operations.contains(StoreWAL.Operation.PUT), "PUT record missing");
        assertTrue(operations.contains(StoreWAL.Operation.DELETE), "DELETE record missing");
        assertTrue(operations.contains(StoreWAL.Operation.RESOLVE), "RESOLVE record missing");
        assertTrue(operations.contains(StoreWAL.Operation.CLEAR), "CLEAR record missing");

        // Every keyed record carries the key and a data object with the complete entry state.
        for (StoreWAL.Record record : records) {
            if (record.operation() != StoreWAL.Operation.CLEAR) {
                assertNotNull(record.getKey(), "keyed WAL record is missing its key");
                assertNotNull(record.getData(), "keyed WAL record is missing its data payload");
            }
        }
        store.disableWAL();
    }

    @Test
    void recoversPutsDeletesAndUnresolvedConflictWithoutSnapshot() throws Exception {
        Path wal = tempDir.resolve("recovery.wal");
        InMemoryKeyValueStore<String, String> original = new InMemoryKeyValueStore<>();
        original.enableWAL(wal);
        original.put("alpha", "one");
        original.put("removed", "gone");
        original.remove("removed");
        original.put("conflict", "from-a", new VectorClock(Map.of("node-a", 1L)));
        original.put("conflict", "from-b", new VectorClock(Map.of("node-b", 1L)));

        List<InMemoryKeyValueStore.Entry<String>> before = original.getConflicts("conflict");
        assertEquals(2, before.size(), "the test must create a genuine multi-version conflict");
        original.disableWAL();

        InMemoryKeyValueStore<String, String> recovered = new InMemoryKeyValueStore<>();
        recovered.enableWAL(wal);

        assertEquals("one", recovered.get("alpha"));
        assertNull(recovered.get("removed"));
        List<InMemoryKeyValueStore.Entry<String>> after = recovered.getConflicts("conflict");
        assertEquals(2, after.size(), "both conflicting versions must survive recovery");

        Map<String, String> beforeValues = valuesByClock(before);
        Map<String, String> afterValues = valuesByClock(after);
        assertEquals(beforeValues, afterValues, "values and vector clocks must round-trip exactly");
        assertEquals(before.get(0).getVersion(), after.get(0).getVersion());
        assertEquals(before.get(1).getVersion(), after.get(1).getVersion());
        recovered.disableWAL();
    }

    @Test
    void recoversResolvedConflictState() throws Exception {
        Path wal = tempDir.resolve("resolved.wal");
        InMemoryKeyValueStore<String, String> original = new InMemoryKeyValueStore<>();
        original.enableWAL(wal);
        original.put("key", "from-a", new VectorClock(Map.of("node-a", 1L)));
        original.put("key", "from-b", new VectorClock(Map.of("node-b", 1L)));
        original.resolveConflict("key", "merged", ResolutionStrategy.Manual.INSTANCE);

        String resolvedValue = original.get("key");
        long resolvedVersion = original.getVersion("key");
        VectorClock resolvedClock = original.getVectorClock("key");
        original.disableWAL();

        InMemoryKeyValueStore<String, String> recovered = new InMemoryKeyValueStore<>();
        recovered.enableWAL(wal);

        assertEquals("merged", resolvedValue);
        assertEquals(resolvedValue, recovered.get("key"));
        assertEquals(1, recovered.getConflicts("key").size());
        assertEquals(resolvedVersion, recovered.getVersion("key"));
        assertEquals(resolvedClock, recovered.getVectorClock("key"));
        recovered.disableWAL();
    }

    @Test
    void saveToFileTruncatesWalAndPostSnapshotWritesStillReplay() throws Exception {
        Path wal = tempDir.resolve("snapshot.wal");
        Path snapshot = tempDir.resolve("snapshot.json");
        InMemoryKeyValueStore<String, String> original = new InMemoryKeyValueStore<>();
        original.enableWAL(wal);
        original.put("before", "snapshot-value");
        original.saveToFile(snapshot.toString());

        assertEquals(0L, Files.size(wal), "a successful snapshot must truncate the WAL");
        assertTrue(Files.size(snapshot) > 0L);

        original.put("after", "wal-only-value");
        original.disableWAL();

        InMemoryKeyValueStore<String, String> recovered = new InMemoryKeyValueStore<>();
        recovered.enableWAL(wal);
        recovered.loadFromFile(snapshot.toString());

        assertEquals("snapshot-value", recovered.get("before"));
        assertEquals("wal-only-value", recovered.get("after"));
        recovered.disableWAL();
    }

    @Test
    void partialTrailingRecordIsIgnoredAndFutureWritesSurvive() throws Exception {
        Path wal = tempDir.resolve("partial.wal");
        InMemoryKeyValueStore<String, String> original = new InMemoryKeyValueStore<>();
        original.enableWAL(wal);
        original.put("alpha", "one");
        original.put("beta", "two");
        original.disableWAL();

        // Simulate an interrupted final append: valid JSON is cut off before its closing brace.
        Files.writeString(wal, "{\"op\":\"PUT\",\"seq\":9999,\"key\":\"broken\"",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        InMemoryKeyValueStore<String, String> recovered = new InMemoryKeyValueStore<>();
        recovered.enableWAL(wal);
        assertEquals("one", recovered.get("alpha"), "valid records before the tail must survive");
        assertEquals("two", recovered.get("beta"));
        assertNull(recovered.get("broken"), "a truncated record must not be applied");

        // New appends after a damaged tail must not be concatenated onto the broken line.
        recovered.put("gamma", "three");
        recovered.disableWAL();

        InMemoryKeyValueStore<String, String> secondRecovery = new InMemoryKeyValueStore<>();
        secondRecovery.enableWAL(wal);
        assertEquals("three", secondRecovery.get("gamma"));
        secondRecovery.disableWAL();
    }

    @Test
    void clearIsReplayedInLogicalOrder() throws Exception {
        Path wal = tempDir.resolve("clear.wal");
        InMemoryKeyValueStore<String, String> original = new InMemoryKeyValueStore<>();
        original.enableWAL(wal);
        original.put("old", "value");
        original.clear();
        original.put("new", "value");
        original.disableWAL();

        InMemoryKeyValueStore<String, String> recovered = new InMemoryKeyValueStore<>();
        recovered.enableWAL(wal);
        assertNull(recovered.get("old"), "CLEAR must remove writes that happened before it");
        assertEquals("value", recovered.get("new"), "writes after CLEAR must remain");
        assertEquals(1, recovered.size());
        recovered.disableWAL();
    }

    @Test
    void ttlMetadataAndExpirationSurviveRecovery() throws Exception {
        Path wal = tempDir.resolve("ttl.wal");
        InMemoryKeyValueStore<String, String> original = new InMemoryKeyValueStore<>();
        original.enableWAL(wal);
        original.put("ttl-key", "ttl-value", 60L);
        Long expectedExpiry = original.getConflicts("ttl-key").get(0).getExpiresAtEpochMillis();
        original.disableWAL();

        InMemoryKeyValueStore<String, String> recovered = new InMemoryKeyValueStore<>();
        recovered.enableWAL(wal);
        assertEquals("ttl-value", recovered.get("ttl-key"));
        assertEquals(expectedExpiry, recovered.getConflicts("ttl-key").get(0).getExpiresAtEpochMillis());
        assertTrue(recovered.hasTTL("ttl-key"));
        assertTrue(recovered.getRemainingTTL("ttl-key") > 0L);
        recovered.disableWAL();
    }

    @Test
    void conditionalAndBatchMutationsSurviveRecovery() throws Exception {
        Path wal = tempDir.resolve("conditional.wal");
        InMemoryKeyValueStore<String, String> original = new InMemoryKeyValueStore<>();
        original.enableWAL(wal);

        original.putAll(Map.of("batch-1", "one", "batch-2", "two"));
        original.putIfAbsent("absent", "inserted");
        original.computeIfAbsent("computed", key -> "generated");
        original.put("present", "before");
        original.computeIfPresent("present", (key, value) -> "after");
        original.put("cas", "old");
        assertTrue(original.compareAndSet("cas", "old", "new"));
        original.put("versioned", "v1");
        assertTrue(original.putIfVersion("versioned", "v2", original.getVersion("versioned")));
        original.computeIfPresent("batch-1", (key, value) -> null);
        original.disableWAL();

        InMemoryKeyValueStore<String, String> recovered = new InMemoryKeyValueStore<>();
        recovered.enableWAL(wal);
        assertNull(recovered.get("batch-1"), "computeIfPresent removal must be logged");
        assertEquals("two", recovered.get("batch-2"));
        assertEquals("inserted", recovered.get("absent"));
        assertEquals("generated", recovered.get("computed"));
        assertEquals("after", recovered.get("present"));
        assertEquals("new", recovered.get("cas"));
        assertEquals("v2", recovered.get("versioned"));
        recovered.disableWAL();
    }

    @Test
    void walCanBeDisabledWithoutCreatingADurableStateFile() throws Exception {
        Path wal = tempDir.resolve("optional.wal");
        InMemoryKeyValueStore<String, String> store = new InMemoryKeyValueStore<>();
        store.put("ephemeral", "value");
        assertNull(store.getWALPath());
        assertFalse(Files.exists(wal));
        store.disableWAL(); // no-op
        assertEquals("value", store.get("ephemeral"));
    }

    private static List<StoreWAL.Record> readRecords(Path wal) throws IOException {
        Gson gson = new Gson();
        List<StoreWAL.Record> records = new ArrayList<>();
        for (String line : Files.readAllLines(wal, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) {
                records.add(gson.fromJson(line, StoreWAL.Record.class));
            }
        }
        return records;
    }

    private static Map<String, String> valuesByClock(List<InMemoryKeyValueStore.Entry<String>> entries) {
        Map<String, String> values = new java.util.TreeMap<>();
        for (InMemoryKeyValueStore.Entry<String> entry : entries) {
            values.put(entry.getVectorClock().toString(), entry.getValue());
        }
        return values;
    }
}