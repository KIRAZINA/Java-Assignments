package minigit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.model.Ref;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for WAL checkpoint compaction, crash-safe replacement, periodic scheduling, and the
 * startup recovery behavior before and after truncation.
 */
public class CheckpointTest {

    @TempDir
    Path tempDir;

    private Repository repo() {
        Repository repository = new Repository(tempDir);
        repository.initialize();
        return repository;
    }

    private static GitObject blob(String text) {
        return new GitObject(ObjectType.BLOB, text.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean walContains(Path wal, String needle) throws Exception {
        return Files.readAllLines(wal, StandardCharsets.UTF_8).stream()
                .anyMatch(line -> line.contains(needle));
    }

    private static Properties metadata(Path path) throws Exception {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            properties.load(in);
        }
        return properties;
    }

    // ==================== Compaction semantics ====================

    @Test
    public void checkpointDropsCommittedHistoryAndKeepsRepositoryState() throws Exception {
        Repository repo = repo();
        ObjectStore store = repo.getObjectStore();
        RefManager refs = repo.getRefManager();
        TransactionManager tm = repo.getTransactionManager();

        String tree = repo.createTree(List.of());
        String commit = repo.createInitialCommit(tree, "Tester <t@example.com>", "checkpoint root");
        Path wal = tm.getWalPath();
        assertTrue(Files.size(wal) > 0, "committed transaction must have written a WAL");

        TransactionManager.CheckpointResult result = tm.checkpoint();

        assertEquals(TransactionManager.CheckpointReason.MANUAL, result.reason());
        assertTrue(result.recordsBefore() >= 4, "BEGIN/WRITE/UPDATE/COMMIT expected");
        assertEquals(0, result.recordsAfter());
        assertEquals(0, result.bytesAfter());
        assertEquals(0, result.transactionsRetained());
        assertEquals(1, result.transactionsRemoved());
        assertEquals(0, Files.size(wal), "committed history must be truncated");

        // Committed state lives in the object store and refs, not in the WAL.
        assertEquals(commit, refs.getCurrentCommit());
        assertTrue(store.exists(commit));

        assertTrue(Files.exists(tm.getCheckpointMetadataPath()));
        Properties properties = metadata(tm.getCheckpointMetadataPath());
        assertEquals("1", properties.getProperty("sequence"));
        assertEquals("MANUAL", properties.getProperty("reason"));
        assertEquals("0", properties.getProperty("records_after"));
        assertEquals(result, tm.getLastCheckpoint().orElseThrow());
        assertEquals(1, tm.getCheckpointCount());

        assertEquals(0, tm.recover(), "an empty WAL has nothing to roll back");
        assertEquals(0, Files.size(wal));
        assertEquals(TransactionManager.CheckpointReason.RECOVERY,
                tm.getLastCheckpoint().orElseThrow().reason());
        assertEquals(2, tm.getCheckpointCount());
    }

    @Test
    public void checkpointRetainsOpenTransactionForRecovery() throws Exception {
        Repository repo = repo();
        ObjectStore store = repo.getObjectStore();
        RefManager refs = repo.getRefManager();
        TransactionManager tm = repo.getTransactionManager();

        String initial = "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed";
        refs.storeRef(Ref.direct("heads/open", initial));
        GitObject orphan = blob("open-transaction-orphan");

        TransactionManager.Transaction tx = tm.begin();
        tx.logWriteObject(orphan.getHash());
        store.store(orphan);
        tx.logUpdateRef("heads/open", initial, orphan.getHash());
        assertTrue(refs.updateRefIfCurrent("heads/open", initial, orphan.getHash()));
        // Deliberately no commit(): this simulates a crash before the success barrier.

        TransactionManager.CheckpointResult result = tm.checkpoint();

        assertEquals(1, result.transactionsRetained());
        assertEquals(0, result.transactionsRemoved());
        assertTrue(result.recordsAfter() >= 3, "BEGIN/WRITE/UPDATE must survive");
        assertTrue(result.bytesAfter() > 0);
        assertTrue(walContains(tm.getWalPath(), "BEGIN"));

        TransactionManager restarted = new TransactionManager(tempDir, store, refs);
        assertEquals(1, restarted.recover());
        assertEquals(initial, refs.resolveRef("heads/open"));
        assertFalse(store.exists(orphan.getHash()));
        assertEquals(0, Files.size(tm.getWalPath()), "resolved WAL must be cleared");
    }

    @Test
    public void checkpointRetainsAbortedTransactionUntilRecovery() throws Exception {
        Repository repo = repo();
        ObjectStore store = repo.getObjectStore();
        RefManager refs = repo.getRefManager();
        TransactionManager tm = repo.getTransactionManager();

        String initial = "1111111111111111111111111111111111111111";
        refs.storeRef(Ref.direct("heads/aborted", initial));
        GitObject orphan = blob("aborted-transaction-orphan");

        try (TransactionManager.Transaction tx = tm.begin()) {
            tx.logWriteObject(orphan.getHash());
            store.store(orphan);
            tx.logUpdateRef("heads/aborted", initial, orphan.getHash());
            assertTrue(refs.updateRefIfCurrent("heads/aborted", initial, orphan.getHash()));
            tx.abort();
        }

        TransactionManager.CheckpointResult result = tm.checkpoint();
        assertEquals(1, result.transactionsRetained());
        assertTrue(walContains(tm.getWalPath(), "ABORT"), "ABORT means rollback pending");

        TransactionManager restarted = new TransactionManager(tempDir, store, refs);
        assertEquals(1, restarted.recover());
        assertEquals(initial, refs.resolveRef("heads/aborted"));
        assertFalse(store.exists(orphan.getHash()));
        assertEquals(0, Files.size(tm.getWalPath()));
    }

    @Test
    public void checkpointKeepsInterleavedOpenTransactionButDropsCommittedOne() throws Exception {
        Repository repo = repo();
        ObjectStore store = repo.getObjectStore();
        TransactionManager tm = repo.getTransactionManager();

        GitObject committed = blob("interleaved-committed");
        GitObject active = blob("interleaved-active");

        TransactionManager.Transaction tx1 = tm.begin();
        TransactionManager.Transaction tx2 = tm.begin();
        tx1.logWriteObject(committed.getHash());
        store.store(committed);
        tx1.commit();
        tx1.close();

        tx2.logWriteObject(active.getHash());
        store.store(active);

        TransactionManager.CheckpointResult result = tm.checkpoint();
        assertEquals(1, result.transactionsRetained());
        assertEquals(1, result.transactionsRemoved());
        assertFalse(walContains(tm.getWalPath(), committed.getHash()),
                "committed transaction history must be dropped");
        assertTrue(walContains(tm.getWalPath(), active.getHash()),
                "open transaction history must be retained");

        TransactionManager restarted = new TransactionManager(tempDir, store, repo.getRefManager());
        assertEquals(1, restarted.recover());
        assertTrue(store.exists(committed.getHash()));
        assertFalse(store.exists(active.getHash()));
    }

    // ==================== Replacement safety ====================

    @Test
    public void repeatedCheckpointIsIdempotentAndLeavesNoTempFiles() throws Exception {
        Repository repo = repo();
        TransactionManager tm = repo.getTransactionManager();
        repo.createInitialCommit(repo.createTree(List.of()), "Tester <t@example.com>", "idempotent");
        Path wal = tm.getWalPath();

        TransactionManager.CheckpointResult first = tm.checkpoint();
        assertTrue(first.recordsBefore() >= 4);
        TransactionManager.CheckpointResult second = tm.checkpoint();

        assertEquals(0, second.recordsBefore());
        assertEquals(0, second.recordsAfter());
        assertEquals(0, second.bytesBefore());
        assertEquals(0, second.bytesAfter());
        assertEquals(0, second.transactionsRetained());
        assertEquals(0, second.transactionsRemoved());
        assertEquals(2, tm.getCheckpointCount());
        assertEquals(second, tm.getLastCheckpoint().orElseThrow());

        assertFalse(Files.exists(wal.resolveSibling("wal.log.checkpoint.tmp")));
        assertFalse(Files.exists(wal.resolveSibling("checkpoint.properties.tmp")));
        assertEquals("2", metadata(tm.getCheckpointMetadataPath()).getProperty("sequence"));
    }

    @Test
    public void malformedWalIsRefusedWithoutTruncation() throws Exception {
        Repository repo = repo();
        TransactionManager tm = repo.getTransactionManager();
        Path wal = tm.getWalPath();
        Files.createDirectories(wal.getParent());
        String content = "BEGIN tx-bad\n"
                + "WRITE_OBJECT tx-bad deadbeef\n"
                + "BOGUS tx-bad\n";
        Files.writeString(wal, content, StandardCharsets.UTF_8);

        assertThrows(IllegalStateException.class, () -> tm.checkpoint());
        assertEquals(content, Files.readString(wal, StandardCharsets.UTF_8));
        assertTrue(tm.getLastCheckpoint().isEmpty());
        assertFalse(Files.exists(tm.getCheckpointMetadataPath()));
    }

    @Test
    public void partialTailRecordIsRefusedWithoutTruncation() throws Exception {
        Repository repo = repo();
        TransactionManager tm = repo.getTransactionManager();
        Path wal = tm.getWalPath();
        Files.createDirectories(wal.getParent());
        String content = "BEGIN tx-tail";
        Files.writeString(wal, content, StandardCharsets.UTF_8);

        assertThrows(IllegalStateException.class, () -> tm.checkpoint());
        assertEquals(content, Files.readString(wal, StandardCharsets.UTF_8));
        assertTrue(tm.getLastCheckpoint().isEmpty());
    }

    // ==================== Scheduling and startup ====================

    @Test
    public void periodicCheckpointTruncatesCommittedHistory() throws Exception {
        Repository repo = repo();
        TransactionManager tm = repo.getTransactionManager();
        repo.createInitialCommit(repo.createTree(List.of()), "Tester <t@example.com>", "periodic");
        Path wal = tm.getWalPath();
        assertTrue(Files.size(wal) > 0);

        tm.startPeriodicCheckpointing(Duration.ofMillis(20));
        tm.startPeriodicCheckpointing(Duration.ofMillis(20)); // idempotent start
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                if (tm.getCheckpointCount() > 0 && Files.exists(wal) && Files.size(wal) == 0) {
                    break;
                }
                Thread.sleep(10);
            }
            assertTrue(tm.getCheckpointCount() > 0, "periodic checkpoint did not run");
            assertEquals(0, Files.size(wal));
            assertEquals(TransactionManager.CheckpointReason.PERIODIC,
                    tm.getLastCheckpoint().orElseThrow().reason());
        } finally {
            tm.stopPeriodicCheckpointing();
        }
    }

    @Test
    public void startupRecoveryTruncatesCommittedHistory() throws Exception {
        Repository repo = repo();
        ObjectStore store = repo.getObjectStore();
        RefManager refs = repo.getRefManager();
        TransactionManager tm = repo.getTransactionManager();
        repo.createInitialCommit(repo.createTree(List.of()), "Tester <t@example.com>", "startup");
        Path wal = tm.getWalPath();
        assertTrue(Files.size(wal) > 0);

        TransactionManager restarted = new TransactionManager(tempDir, store, refs);
        assertEquals(0, restarted.recover());
        assertEquals(0, Files.size(wal), "resolved committed history must be truncated");
        assertEquals(TransactionManager.CheckpointReason.RECOVERY,
                restarted.getLastCheckpoint().orElseThrow().reason());
        assertEquals(0, restarted.recover(), "a second startup has nothing left to do");
    }

    @Test
    public void startupAfterCheckpointKeepsCommittedRepositoryState() throws Exception {
        Repository repo = repo();
        String tree = repo.createTree(List.of());
        String commit = repo.createInitialCommit(tree, "Tester <t@example.com>", "restart");
        repo.createBranch("main", commit);

        repo.getTransactionManager().checkpoint();
        assertEquals(0, Files.size(repo.getTransactionManager().getWalPath()));

        Repository restarted = new Repository(tempDir);
        restarted.initialize();

        assertEquals(commit, restarted.getRefManager().getCurrentCommit());
        assertTrue(restarted.getObjectStore().exists(commit));
        assertEquals(0, Files.size(restarted.getTransactionManager().getWalPath()));
    }
}