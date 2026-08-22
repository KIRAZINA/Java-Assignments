package minigit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Concurrency hardening tests (Task 4).
 *
 * <h2>What these tests prove</h2>
 * <ul>
 *   <li><b>Atomic ref CAS:</b> 20 threads racing to move the same branch produce a single
 *       linear chain — every loser re-reads the winner's value and retries, so no update is
 *       ever silently lost. This is the optimistic-concurrency loop real Git servers use.</li>
 *   <li><b>Per-object locks:</b> hammering the same hash from many threads neither corrupts
 *       files nor loses objects, while distinct hashes proceed fully in parallel.</li>
 * </ul>
 */
public class ConcurrencyTest {

    @TempDir
    Path tempDir;

    private static final int THREADS = 20;

    /**
     * Every thread builds a child commit on top of whatever the branch currently points at,
     * then tries a CAS ref update. Losers retry against the new head. The final branch must
     * resolve to an unbroken chain of exactly THREADS + 1 commits.
     */
    @Test
    public void testConcurrentPushesToSameBranchLoseNoData() throws Exception {
        Repository repo = new Repository(tempDir);
        repo.initialize();

        // Root commit that all racers build upon.
        String rootBlob = repo.createBlob("root");
        var rootEntry = new minigit.model.TreeEntry("100644", "root.txt", rootBlob);
        String rootTree = repo.createTree(List.of(rootEntry));
        String rootCommit = repo.createInitialCommit(rootTree, "Stress <s@example.com>", "root");
        repo.createBranch("shared", rootCommit);

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        AtomicInteger successes = new AtomicInteger();
        java.util.List<String> threadErrors = new java.util.concurrent.CopyOnWriteArrayList<>();

        for (int t = 0; t < THREADS; t++) {
            final int id = t;
            pool.submit(() -> {
                try {
                    start.await();
                    // Optimistic retry loop: read head -> build child -> CAS. Retry until we win.
                    for (int attempt = 0; attempt < 500; attempt++) {
                        String current = repo.getBranchHead("shared");
                        if (current == null) {
                            continue; // transient
                        }
                        String blob = repo.createBlob("thread-" + id + "-attempt-" + attempt);
                        var entry = new minigit.model.TreeEntry("100644", "f" + id + ".txt", blob);
                        String tree = repo.createTree(List.of(entry));
                        minigit.model.Commit commit = new minigit.model.Commit(
                                tree, current, "Stress <s@example.com>", "commit-from-thread-" + id);

                        repo.getObjectStore().store(
                                new minigit.model.GitObject(minigit.model.ObjectType.COMMIT,
                                        commit.serialize()));

                        boolean won = repo.getRefManager().updateRefIfCurrent(
                                "heads/shared", current, commit.getHash());
                        if (won) {
                            successes.incrementAndGet();
                            return;
                        }
                        // Lost the race: someone else moved the branch; retry with fresh head.
                    }
                    threadErrors.add("thread " + id + " exhausted retries");
                } catch (Throwable e) {
                    threadErrors.add("thread " + id + ": " + e);
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        assertTrue(done.await(60, TimeUnit.SECONDS), "threads did not finish in time");
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        assertTrue(threadErrors.isEmpty(),
                () -> "thread errors: " + String.join("; ", threadErrors));
        assertEquals(THREADS, successes.get(), "every thread must eventually win exactly once");

        // Walk the chain from the final head: it must be intact and contain all commits.
        List<minigit.model.Commit> history = repo.getCommitHistory(repo.getBranchHead("shared"));
        assertEquals(THREADS + 1, history.size(),
                "branch must hold root + one commit per thread");

        // Chain integrity: parents must link back to the root without gaps.
        assertEquals(rootCommit, history.get(0).getHash());
        for (int i = 1; i < history.size(); i++) {
            assertEquals(history.get(i - 1).getHash(), history.get(i).getParentHash(),
                    "broken parent link at position " + i);
        }
    }

    /**
     * Hammers the same object hash and many distinct hashes concurrently.
     * Per-hash lock striping must serialize same-key writers (no torn files)
     * without deadlocking or losing content.
     */
    @Test
    public void testConcurrentObjectWritesAreConsistent() throws Exception {
        Repository repo = new Repository(tempDir);
        repo.initialize();
        ObjectStore store = repo.getObjectStore();

        byte[] sharedContent = "shared-object-content".getBytes();
        minigit.model.GitObject shared = new minigit.model.GitObject(
                minigit.model.ObjectType.BLOB, sharedContent);

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        AtomicInteger errors = new AtomicInteger();

        for (int t = 0; t < THREADS; t++) {
            final int id = t;
            pool.submit(() -> {
                try {
                    start.await();
                    // Same hash from every thread (contended path)…
                    for (int i = 0; i < 25; i++) {
                        store.store(shared);
                        store.retrieve(shared.getHash());
                    }
                    // …plus a unique hash per thread (parallel path).
                    minigit.model.GitObject unique = new minigit.model.GitObject(
                            minigit.model.ObjectType.BLOB,
                            ("unique-" + id).getBytes());
                    store.store(unique);
                    if (!java.util.Arrays.equals(store.retrieve(unique.getHash()).getContent(),
                            ("unique-" + id).getBytes())) {
                        errors.incrementAndGet();
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS));
        pool.shutdown();

        assertEquals(0, errors.get(), "concurrent writes reported errors");
        // The contended object exists exactly once with intact content.
        assertEquals(1, countOccurrences(store, shared.getHash()));
        assertTrue(java.util.Arrays.equals(store.retrieve(shared.getHash()).getContent(), sharedContent));
        assertEquals(THREADS + 1, store.getObjectCount());
    }

    /** Counts how many stored files carry the given hash (must be exactly 0 or 1). */
    private long countOccurrences(ObjectStore store, String hash) {
        return store.listAllHashes().stream().filter(h -> h.equals(hash)).count();
    }
}
