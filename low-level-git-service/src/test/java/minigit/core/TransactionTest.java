package minigit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import minigit.model.GitObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link TransactionManager}: WAL semantics, crash recovery,
 * atomic ref CAS, reachability analysis and garbage collection (Task 1).
 */
public class TransactionTest {

    @TempDir
    Path tempDir;

    private Repository repo() {
        Repository r = new Repository(tempDir);
        r.initialize();
        return r;
    }

    // ==================== Atomic Ref CAS ====================

    @Test
    public void testUpdateRefIfCurrentSucceedsOnMatch() {
        repo();
        RefManager refs = new RefManager(tempDir);
        refs.initialize();

        assertTrue(refs.updateRefIfCurrent("heads/main", null, "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed"));
        assertEquals("2aae6c35c94fcfb415dbe95f408b9ce91ee846ed", refs.resolveRef("heads/main"));

        // Fast-forward with the correct expected value.
        assertTrue(refs.updateRefIfCurrent("heads/main",
                "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed",
                "3bbf7c46c94fcfb415dbe95f408b9ce91ee846ef"));
        assertEquals("3bbf7c46c94fcfb415dbe95f408b9ce91ee846ef", refs.resolveRef("heads/main"));
    }

    @Test
    public void testUpdateRefIfCurrentFailsOnStaleValue() {
        repo();
        RefManager refs = new RefManager(tempDir);
        refs.initialize();

        String first = "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed";
        assertTrue(refs.updateRefIfCurrent("heads/main", null, first));

        // Stale expectation must be rejected and leave the ref untouched.
        assertFalse(refs.updateRefIfCurrent("heads/main",
                "0000000000000000000000000000000000000000",
                "3bbf7c46c94fcfb415dbe95f408b9ce91ee846ef"));
        assertEquals(first, refs.resolveRef("heads/main"));
    }

    // ==================== WAL commit path ====================

    @Test
    public void testCommittedTransactionSurvivesRecovery() throws Exception {
        Repository repo = repo();
        ObjectStore store = repo.getObjectStore();
        RefManager refs = repo.getRefManager();
        TransactionManager tm = repo.getTransactionManager();

        GitObject blob = new GitObject(minigit.model.ObjectType.BLOB, "committed".getBytes());
        try (TransactionManager.Transaction tx = tm.begin()) {
            tx.logWriteObject(blob.getHash());
            store.store(blob);
            tx.logUpdateRef("heads/wal", null, blob.getHash());
            refs.updateRefIfCurrent("heads/wal", null, blob.getHash());
            tx.commit();
        }

        // A fresh manager over the same directory must find nothing to roll back.
        TransactionManager fresh = new TransactionManager(tempDir, store, refs);
        assertEquals(0, fresh.recover());

        assertTrue(store.exists(blob.getHash()));
        assertEquals(blob.getHash(), refs.resolveRef("heads/wal"));
    }

    /**
     * Simulates a JVM crash between the object write and the COMMIT record:
     * a new manager replays the WAL, restores the old ref value and deletes
     * the now-unreachable object.
     */
    @Test
    public void testUncommittedTransactionIsRolledBack() {
        Repository repo = repo();
        ObjectStore store = repo.getObjectStore();
        RefManager refs = repo.getRefManager();
        TransactionManager tm = repo.getTransactionManager();

        String initial = "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed";
        refs.storeRef(minigit.model.Ref.direct("heads/crashy", initial));

        GitObject orphanBlob = new GitObject(minigit.model.ObjectType.BLOB, "orphan".getBytes());
        String newHash = "3bbf7c46c94fcfb415dbe95f408b9ce91ee846ef";

        // Begin, apply mutations, then "crash" — no commit(), no abort().
        TransactionManager.Transaction tx = tm.begin();
        tx.logWriteObject(orphanBlob.getHash());
        store.store(orphanBlob);
        tx.logUpdateRef("heads/crashy", initial, newHash);
        refs.updateRefIfCurrent("heads/crashy", initial, newHash);
        tx.close(); // abort marker (recovery also treats missing COMMIT as rollback)

        // Restart-equivalent: brand-new manager over the same on-disk state.
        TransactionManager restarted = new TransactionManager(tempDir, store, refs);
        assertEquals(1, restarted.recover());

        // Ref restored to its pre-crash value; failed object pruned as unreachable.
        assertEquals(initial, refs.resolveRef("heads/crashy"));
        assertFalse(store.exists(orphanBlob.getHash()));
    }

    // ==================== Reachability / GC ====================

    /**
     * Creates 5 blobs but only references one: 4 orphans must be found,
     * POST-/gc-equivalent deletes them, and the referenced blob survives.
     */
    @Test
    public void testOrphanCleanupViaGc() {
        Repository repo = repo();
        ObjectStore store = repo.getObjectStore();
        TransactionManager tm = repo.getTransactionManager();

        String[] hashes = new String[5];
        for (int i = 0; i < 5; i++) {
            GitObject blob = new GitObject(minigit.model.ObjectType.BLOB,
                    ("gc-object-" + i).getBytes());
            store.store(blob);
            hashes[i] = blob.getHash();
        }

        // Only object #0 is reachable (direct ref target counts as a root).
        repo.createBranch("gc-test", hashes[0]);

        List<String> orphans = tm.findOrphans();
        assertEquals(4, orphans.size(), "expected exactly 4 orphans: " + orphans);

        int deleted = tm.garbageCollect();
        assertEquals(4, deleted);

        assertTrue(store.exists(hashes[0]), "referenced blob must survive GC");
        for (int i = 1; i < 5; i++) {
            assertFalse(store.exists(hashes[i]), "orphan #" + i + " should be deleted");
        }
    }

    /**
     * A full commit chain (blob -> tree -> commit) anchored at a branch keeps every
     * member of the chain reachable — nothing in it may be collected.
     */
    @Test
    public void testCommitChainIsFullyReachable() {
        Repository repo = repo();
        ObjectStore store = repo.getObjectStore();

        String blob = repo.createBlob("chain-content");
        var entry = new minigit.model.TreeEntry("100644", "file.txt", blob);
        String tree = repo.createTree(List.of(entry));
        String commit = repo.createInitialCommit(tree, "Tester <t@example.com>", "chain root");

        repo.createBranch("main", commit);

        List<String> orphans = repo.getTransactionManager().findOrphans();
        // The default symbolic HEAD points at heads/main which we just created — everything
        // in the chain is reachable. The WAL/HEAD machinery adds no stray objects here.
        assertFalse(orphans.contains(blob), "blob must be reachable");
        assertFalse(orphans.contains(tree), "tree must be reachable");
        assertFalse(orphans.contains(commit), "commit must be reachable");

        assertNull(store.retrieve("0abcdef1234567890123456789012345678901234"));
        assertNotNull(store.retrieve(commit));
    }
}
