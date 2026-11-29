package minigit.core;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 1.3: shared transactions vs. exclusive reachability GC.
 */
class RepositoryConcurrencyTest {

    @TempDir
    Path tempDir;

    private Repository newRepository() {
        Repository repository = new Repository(tempDir);
        repository.initialize();
        return repository;
    }

    @Test
    void transactionsRunInParallelUnderSharedReadLocks() throws Exception {
        Repository repository = newRepository();
        TransactionManager transactions = repository.getTransactionManager();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);

        try {
            var task = (java.util.concurrent.Callable<Void>) () -> {
                try (TransactionManager.Transaction tx = transactions.begin()) {
                    bothStarted.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("timed out waiting to release transactions");
                    }
                    tx.commit();
                }
                return null;
            };

            Future<Void> first = pool.submit(task);
            Future<Void> second = pool.submit(task);

            assertTrue(bothStarted.await(5, TimeUnit.SECONDS),
                    "both transactions should start while the other is still open");
            assertEquals(2, repository.getLockManager().getReadLockCount(),
                    "transactions should hold shared, not exclusive, locks");

            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            assertEquals(0, repository.getLockManager().getReadLockCount());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void activeTransactionBlocksGarbageCollectionUntilCommit() throws Exception {
        Repository repository = newRepository();
        TransactionManager transactions = repository.getTransactionManager();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        TransactionManager.Transaction tx = transactions.begin();

        try {
            Future<Integer> gc = pool.submit(transactions::garbageCollect);

            await(repository.getLockManager()::hasQueuedThreads,
                    "GC should queue behind the active transaction");
            assertFalse(gc.isDone(), "GC must not sweep while a transaction is active");
            assertThrows(TimeoutException.class, () -> gc.get(200, TimeUnit.MILLISECONDS));

            tx.commit();
            assertEquals(0, gc.get(5, TimeUnit.SECONDS));
        } finally {
            tx.close();
            pool.shutdownNow();
        }
    }

    @Test
    void activeGarbageCollectionBlocksNewTransactionsUntilSweepCompletes() throws Exception {
        RepositoryLockManager locks = new RepositoryLockManager();
        BlockingObjectStore store = new BlockingObjectStore(tempDir, locks);
        RefManager refs = new RefManager(tempDir, new StorageMetrics(), locks);
        TransactionManager transactions = new TransactionManager(tempDir, store, refs, locks);

        store.initialize();
        refs.initialize();
        transactions.initialize();
        store.store(new GitObject(ObjectType.BLOB, "gc-blocking-orphan".getBytes(StandardCharsets.UTF_8)));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch transactionAcquired = new CountDownLatch(1);
        CountDownLatch releaseTransaction = new CountDownLatch(1);
        Future<Integer> gc = pool.submit(transactions::garbageCollect);
        Future<Void> begin = pool.submit(() -> {
            try (TransactionManager.Transaction tx = transactions.begin()) {
                transactionAcquired.countDown();
                if (!releaseTransaction.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("timed out waiting to close transaction");
                }
            }
            return null;
        });

        try {
            assertTrue(store.deleteEntered.await(5, TimeUnit.SECONDS),
                    "GC should reach the exclusive sweep");
            await(locks::hasQueuedThreads, "new transaction should queue behind GC");
            assertThrows(TimeoutException.class, () -> begin.get(200, TimeUnit.MILLISECONDS));

            store.allowDelete.countDown();
            assertEquals(1, gc.get(5, TimeUnit.SECONDS),
                    "the unreachable object should be swept once GC owns the barrier");

            assertTrue(transactionAcquired.await(5, TimeUnit.SECONDS),
                    "transaction should start after the sweep releases the write lock");
            releaseTransaction.countDown();
            begin.get(5, TimeUnit.SECONDS);
            assertEquals(0, locks.getReadLockCount());
        } finally {
            store.allowDelete.countDown();
            releaseTransaction.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void queuedGarbageCollectorGetsPriorityOverNewTransactions() throws Exception {
        Repository repository = newRepository();
        TransactionManager transactions = repository.getTransactionManager();
        RepositoryLockManager locks = repository.getLockManager();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch transactionAcquired = new CountDownLatch(1);
        CountDownLatch releaseTransaction = new CountDownLatch(1);
        TransactionManager.Transaction active = transactions.begin();

        Future<Integer> gc = pool.submit(transactions::garbageCollect);
        Future<Void> queued;

        try {
            await(locks::hasQueuedThreads, "GC should queue behind the active transaction");
            queued = pool.submit(() -> {
                try (TransactionManager.Transaction tx = transactions.begin()) {
                    transactionAcquired.countDown();
                    if (!releaseTransaction.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("timed out waiting to close queued transaction");
                    }
                }
                return null;
            });
            assertThrows(TimeoutException.class,
                    () -> queued.get(200, TimeUnit.MILLISECONDS),
                    "fair lock must not let a new transaction barge ahead of queued GC");

            active.commit();
            assertEquals(0, gc.get(5, TimeUnit.SECONDS));
            assertTrue(transactionAcquired.await(5, TimeUnit.SECONDS),
                    "queued transaction should start only after the sweep completes");
            releaseTransaction.countDown();
            queued.get(5, TimeUnit.SECONDS);
            assertEquals(0, locks.getReadLockCount());
        } finally {
            active.close();
            releaseTransaction.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void commitAbortAndExceptionalCloseReleaseTheReadLock() throws Exception {
        Repository repository = newRepository();
        TransactionManager transactions = repository.getTransactionManager();
        RepositoryLockManager locks = repository.getLockManager();

        TransactionManager.Transaction committed = transactions.begin();
        assertEquals(1, locks.getReadLockCount());
        committed.commit();
        assertEquals(0, locks.getReadLockCount());
        committed.close(); // idempotent after success
        assertEquals(0, locks.getReadLockCount());

        TransactionManager.Transaction aborted = transactions.begin();
        assertEquals(1, locks.getReadLockCount());
        aborted.abort();
        assertEquals(0, locks.getReadLockCount());
        aborted.close();

        assertThrows(RuntimeException.class, () -> {
            try (TransactionManager.Transaction failing = transactions.begin()) {
                throw new RuntimeException("simulated transaction failure");
            }
        });
        assertEquals(0, locks.getReadLockCount(),
                "try-with-resources must abort and release the lock on exceptions");
    }

    @Test
    void boundedWriteWaitFailsInsteadOfHangingBehindATransaction() throws Exception {
        RepositoryLockManager locks = new RepositoryLockManager(Duration.ofMillis(100));
        Repository repository = new Repository(tempDir, locks);
        repository.initialize();
        TransactionManager transactions = repository.getTransactionManager();

        TransactionManager.Transaction tx = transactions.begin();
        try {
            RepositoryLockTimeoutException timeout = assertThrows(
                    RepositoryLockTimeoutException.class, transactions::garbageCollect);
            assertTrue(timeout.getMessage().contains("write lock"),
                    "timeout should identify the blocked lock mode");
        } finally {
            tx.close();
        }
        assertEquals(0, locks.getReadLockCount());
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), message);
    }

    /** Blocks inside delete so the test can observe that GC owns the exclusive lock. */
    private static final class BlockingObjectStore extends ObjectStore {
        private final CountDownLatch deleteEntered = new CountDownLatch(1);
        private final CountDownLatch allowDelete = new CountDownLatch(1);

        private BlockingObjectStore(Path gitRoot, RepositoryLockManager locks) {
            super(gitRoot, new StorageMetrics(), locks);
        }

        @Override
        public boolean delete(String hash) {
            deleteEntered.countDown();
            try {
                if (!allowDelete.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("timed out waiting to finish GC delete");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while blocking GC", e);
            }
            return super.delete(hash);
        }
    }
}
