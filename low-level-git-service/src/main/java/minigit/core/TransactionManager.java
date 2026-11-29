package minigit.core;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.model.TreeEntry;
import minigit.util.PathUtils;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Write-ahead-log (WAL) transaction manager — the fix for the catalog's
 * "no atomic transactions: orphan objects on crash" limitation.
 *
 * <h2>Why a WAL?</h2>
 * <p>A "push" is not one operation but a sequence: store N objects, then swing one or more refs.
 * If the process dies between those steps you get orphaned objects (harmless garbage) or, worse,
 * a ref pointing at an object that was never fully written. Databases solve this with a
 * write-ahead log: <em>intent</em> is recorded durably BEFORE the mutation is attempted, and on
 * restart the log is replayed to finish or undo partial work. We apply the same discipline:</p>
 *
 * <pre>
 *   BEGIN        &lt;txid&gt;
 *   WRITE_OBJECT &lt;txid&gt; &lt;hash&gt;        # intent to create this object
 *   UPDATE_REF   &lt;txid&gt; &lt;ref&gt; &lt;old|-&gt; &lt;new&gt;   # intent to move this ref
 *   COMMIT       &lt;txid&gt;               # success barrier
 *   ABORT        &lt;txid&gt;               # rollback requested; records stay in the log
 * </pre>
 *
 * <p>Every append goes through {@link FileChannel#force(boolean)} so the record survives process
 * death the way an fsync'd database log does.</p>
 *
 * <h2>Concurrency with GC</h2>
 * <p>{@link #begin()} acquires the repository's shared read lock and releases it only on
 * COMMIT, ABORT, or close; {@link #garbageCollect()} takes the exclusive write lock. Multiple
 * transactions therefore run in parallel, while a sweep waits for every active transaction and
 * blocks new ones from starting. The same fair {@link RepositoryLockManager} is used by the
 * object store and ref manager, so a transaction cannot have its object created by one operation
 * and swept before the ref that publishes it is written.</p>
 *
 * <h2>Recovery</h2>
 * <p>{@link #recover()} scans the log at startup. Transactions with BEGIN but no COMMIT are
 * rolled back: refs mentioned in their UPDATE_REF records are restored to their old value
 * (only if they still carry the new value — CAS-style, never clobbering concurrent work), and
 * objects written by the failed transaction that are NOT reachable from any surviving ref are
 * deleted.</p>
 *
 * <p>{@link WalParser} validates the exact token arity and transaction state transitions. A
 * crash can leave an unterminated final record, a partial token, or trailing NUL padding; recovery
 * truncates only that damaged tail and replays the valid prefix. Corruption followed by another
 * record is fatal: the parser throws {@link WALCorruptedException}, and initialization stops
 * rather than skipping a possible COMMIT or undo record.</p>
 *
 * <h2>Checkpointing and truncation</h2>
 * <p>The object store and ref files are the durable committed state; the WAL only needs to
 * describe work that might still have to be rolled back. A checkpoint therefore rewrites the log
 * with exactly the records of transactions that have <em>not</em> committed: open transactions and
 * transactions that ended with {@code ABORT} but have not been recovered yet. Records of committed
 * transactions are historical and are dropped. This is a compaction, not a full repository dump:
 * replaying the compacted log produces the same recovery decisions as replaying the original log,
 * while its size is proportional to <em>unresolved</em> work rather than total history.</p>
 *
 * <p>The replacement is crash-safe: the new log is written to a sibling temp file, forced, and
 * atomically renamed over {@code wal.log} while {@link #walLock} blocks appends. A crash before the
 * rename leaves the old log untouched; a crash after it leaves only the retained records. The
 * checkpoint metadata file is advisory observability data and is never required for recovery.</p>
 *
 * <p>{@link #recover()} truncates the WAL after a successful rollback, because every pending
 * transaction has then been resolved. Thus a clean startup is O(1) in WAL size, and a crash
 * between checkpoints replays only the work performed since the last checkpoint.</p>
 *
 * <h2>Garbage collection</h2>
 * <p>{@link #findOrphans()} / {@link #garbageCollect()} implement Git's reachability analysis:
 * starting from every direct ref target we walk commit → parent links and tree → entry links,
 * marking every object we can touch. Anything in the object directory the walk never marks is
 * unreachable and safe to delete.</p>
 */
public class TransactionManager {

    private final Path walPath;
    private final ObjectStore objectStore;
    private final RefManager refManager;
    /** Shared repository barrier: transactions are readers, GC is the writer. */
    private final RepositoryLockManager lockManager;

    /** Advisory metadata written after each successful checkpoint. */
    private static final String CHECKPOINT_METADATA_FILE = "checkpoint.properties";
    /** Sibling temp file used to publish a compacted WAL atomically. */
    private static final String CHECKPOINT_TMP_FILE = "wal.log.checkpoint.tmp";
    private static final String METADATA_TMP_FILE = "checkpoint.properties.tmp";

    /** Serializes all WAL appends and checkpoint replacements. */
    private final Object walLock = new Object();
    /** Monotonic transaction id source. */
    private final AtomicLong txCounter = new AtomicLong();
    /** Number of successful checkpoints, used as the metadata sequence number. */
    private final AtomicLong checkpointSequence = new AtomicLong();

    private volatile CheckpointResult lastCheckpoint;
    /** Guarded by {@code this}; recreated on every start so stop/start is supported. */
    private ScheduledExecutorService checkpointScheduler;
    private ScheduledFuture<?> checkpointTask;

    public TransactionManager(Path gitRoot, ObjectStore objectStore, RefManager refManager) {
        this(gitRoot, objectStore, refManager, objectStore.getLockManager());
    }

    /**
     * Creates a transaction manager sharing the repository-wide read/write barrier.
     *
     * @param gitRoot     repository root
     * @param objectStore object store used by transactions and recovery
     * @param refManager  ref manager used by transactions and recovery
     * @param lockManager barrier shared with object/ref managers and GC
     */
    public TransactionManager(Path gitRoot, ObjectStore objectStore, RefManager refManager,
                              RepositoryLockManager lockManager) {
        this.walPath = gitRoot.resolve(".mini-git").resolve("transactions").resolve("wal.log");
        this.objectStore = java.util.Objects.requireNonNull(objectStore, "objectStore");
        this.refManager = java.util.Objects.requireNonNull(refManager, "refManager");
        this.lockManager = java.util.Objects.requireNonNull(lockManager, "lockManager");
    }

    /** @return the shared repository lock manager. */
    public RepositoryLockManager getLockManager() {
        return lockManager;
    }

    /** Ensures the transactions directory exists. Called by {@code Repository.initialize()}. */
    public void initialize() {
        PathUtils.ensureDirectoryExists(walPath.getParent());
        // A previous process may have died between writing the compacted temp file and the
        // atomic rename. The old WAL is authoritative, so the temp file is safe to discard.
        try {
            Files.deleteIfExists(checkpointTempPath());
            Files.deleteIfExists(metadataTempPath());
        } catch (IOException e) {
            System.err.println("Could not remove stale checkpoint temp file: " + e.getMessage());
        }
    }

    public Path getWalPath() {
        return walPath;
    }

    /** @return path of the advisory checkpoint metadata file. */
    public Path getCheckpointMetadataPath() {
        return walPath.resolveSibling(CHECKPOINT_METADATA_FILE);
    }

    /** @return the most recent successful manual, periodic, or recovery checkpoint, if any. */
    public Optional<CheckpointResult> getLastCheckpoint() {
        return Optional.ofNullable(lastCheckpoint);
    }

    /** @return number of successful checkpoint replacements since this manager was created. */
    public long getCheckpointCount() {
        return checkpointSequence.get();
    }

    // ==================== Transaction API ====================

    /**
     * Begins a new transaction by durably appending its BEGIN record.
     */
    public Transaction begin() {
        String id = "tx-" + System.nanoTime() + "-" + txCounter.incrementAndGet();
        // The read lock is held from BEGIN until COMMIT/ABORT/close. GC needs the write lock,
        // so it cannot sweep an object that this transaction is about to link.
        RepositoryLockManager.LockHandle readLock = lockManager.acquireReadLock();
        try {
            append("BEGIN " + id);
            return new Transaction(id, readLock);
        } catch (RuntimeException e) {
            readLock.close();
            throw e;
        }
    }

    /**
     * A unit of work covering object writes plus the ref updates that publish them.
     * Use try-with-resources: closing without committing aborts the transaction, which makes
     * it eligible for rollback on the next recovery scan.
     */
    public class Transaction implements AutoCloseable {

        final String id;
        volatile boolean committed = false;
        volatile boolean aborted = false;
        private final RepositoryLockManager.LockHandle readLock;
        private boolean lockReleased = false;

        final List<String> writtenObjects = new ArrayList<>();
        final List<RefUpdate> refUpdates = new ArrayList<>();

        Transaction(String id, RepositoryLockManager.LockHandle readLock) {
            this.id = id;
            this.readLock = readLock;
        }

        /** Releases the shared repository lock exactly once, from any exit path. */
        private synchronized void releaseLock() {
            if (!lockReleased) {
                lockReleased = true;
                readLock.close();
            }
        }

        /** Records intent to create an object and returns once the WAL entry is durable. */
        public void logWriteObject(String hash) {
            if (!writtenObjects.contains(hash)) {
                append("WRITE_OBJECT " + id + " " + hash);
                writtenObjects.add(hash);
            }
        }

        /**
         * Records intent to move a ref. Pass oldHash=null when creating a ref.
         */
        public void logUpdateRef(String refName, String oldHash, String newHash) {
            append("UPDATE_REF " + id + " " + refName + " " + (oldHash == null ? "-" : oldHash)
                    + " " + newHash);
            refUpdates.add(new RefUpdate(refName, oldHash, newHash));
        }

        /** Success barrier: after this line the transaction will never be rolled back. */
        public void commit() {
            try {
                append("COMMIT " + id);
                committed = true;
            } finally {
                releaseLock();
            }
        }

        /** Appends an ABORT marker; the transaction's records stay in the WAL for recovery. */
        public void abort() {
            try {
                if (!committed && !aborted) {
                    append("ABORT " + id);
                    aborted = true;
                }
            } finally {
                releaseLock();
            }
        }

        @Override
        public void close() {
            try {
                if (!committed && !aborted) {
                    abort();
                }
            } finally {
                releaseLock();
            }
        }
    }

    record RefUpdate(String refName, String oldHash, String newHash) {
    }

    /** Why a checkpoint ran. Recovery uses the same atomic replacement path as manual/periodic. */
    public enum CheckpointReason {
        MANUAL,
        PERIODIC,
        RECOVERY
    }

    /**
     * Observable outcome of one WAL checkpoint.
     *
     * @param reason                trigger for the checkpoint
     * @param recordsBefore         non-blank WAL records before compaction
     * @param recordsAfter          records retained in the compacted WAL
     * @param bytesBefore           WAL size before compaction
     * @param bytesAfter            WAL size after compaction
     * @param transactionsRetained  open or aborted transactions whose records were kept
     * @param transactionsRemoved   committed transactions whose history was dropped
     * @param durationMillis        wall-clock duration of the checkpoint
     */
    public record CheckpointResult(CheckpointReason reason,
                                   long recordsBefore,
                                   long recordsAfter,
                                   long bytesBefore,
                                   long bytesAfter,
                                   int transactionsRetained,
                                   int transactionsRemoved,
                                   long durationMillis) {
    }

    // ==================== Recovery ====================

    /**
     * Replays the WAL, rolling back every transaction that has no COMMIT record. An explicit
     * ABORT is a request to roll back, not a success barrier. After a successful rollback the
     * now-resolved WAL is cleared atomically, so repeated startups do not replay the same failure.
     * A damaged final record is truncated to the last complete record boundary before rollback.
     *
     * <p>Repository startup invokes recovery under the exclusive repository write lock; direct
     * callers should treat this as a startup-only operation.</p>
     *
     * @return number of uncommitted transactions rolled back
     * @throws WALCorruptedException if the durable middle of the log is structurally corrupt
     * @throws WALStorageException   if the WAL cannot be read, repaired, or cleared durably
     */
    public int recover() {
        try (RepositoryLockManager.LockHandle ignored = lockManager.acquireReadLock()) {
            return recoverLocked();
        }
    }

    private int recoverLocked() {
        long startNanos = System.nanoTime();

        // Hold the append lock for the whole recovery: no new transaction can slip between the
        // scan, the rollback, and the truncation of the now-resolved records.
        synchronized (walLock) {
            if (!Files.exists(walPath)) {
                return 0;
            }

            WalParser.ParsedWal parsed;
            try {
                parsed = WalParser.parse(walPath, true);
            } catch (WALCorruptedException e) {
                // Never let initialization continue after middle-of-log damage: a skipped
                // record could hide a COMMIT or an undo and poison the repository state.
                System.err.println("FATAL WAL corruption; repository initialization aborted: "
                        + e.getMessage());
                throw e;
            } catch (WALStorageException e) {
                System.err.println("FATAL WAL storage error; repository initialization aborted: "
                        + e.getMessage());
                throw e;
            }

            if (parsed.hasTailCorruption()) {
                WalParser.TailCorruption tail = parsed.tailCorruption();
                System.err.println("WAL tail corruption repaired in " + walPath
                        + " at line " + tail.lineNumber() + ": " + tail.reason()
                        + "; discarded " + tail.discardedBytes() + " byte(s), retained "
                        + parsed.validBytes() + " byte(s)");
            }

            long bytesBefore = parsed.originalBytes();
            long recordsBefore = parsed.validRecords();
            int rolledBack = 0;
            Set<String> deletableObjects = new HashSet<>();
            List<RefUpdate> refUndos = new ArrayList<>();

            for (WalParser.TransactionState tx : parsed.pendingTransactions()) {
                rolledBack++;
                for (WalParser.Record rec : tx.rollbackRecords()) {
                    switch (rec.command()) {
                        case WRITE_OBJECT -> deletableObjects.add(rec.args().get(0));
                        case UPDATE_REF -> {
                            String oldHash = "-".equals(rec.args().get(1))
                                    ? null : rec.args().get(1);
                            // Reversed direction: current value -> value to restore.
                            refUndos.add(new RefUpdate(rec.args().get(0), rec.args().get(2), oldHash));
                        }
                        default -> {
                            // BEGIN / COMMIT / ABORT carry no additional undo action.
                        }
                    }
                }
            }

            // Undo refs first (CAS-guarded: only if still carrying the failed tx's value).
            boolean rollbackComplete = true;
            for (RefUpdate undo : refUndos) {
                try {
                    minigit.model.Ref current = refManager.getRef(undo.refName());
                    if (current != null && current.isDirect()
                            && current.getTarget().equalsIgnoreCase(undo.oldHash())) {
                        if (undo.newHash() == null) {
                            refManager.deleteRef(undo.refName());
                        } else {
                            refManager.updateRefIfCurrent(undo.refName(), undo.oldHash(), undo.newHash());
                        }
                    }
                } catch (RuntimeException e) {
                    // Do not clear the WAL if a ref could not be reconciled: the record is still
                    // needed for the next recovery attempt. A genuinely missing or already
                    // advanced ref is the normal CAS-mismatch case and does not throw.
                    rollbackComplete = false;
                    System.err.println("WAL recovery could not restore ref " + undo.refName()
                            + ": " + e.getMessage());
                }
            }

            // Then delete orphaned objects from failed writes (never reachable ones). Skip the
            // whole repository walk when there is nothing to delete: after a checkpoint this is
            // the common case, and it keeps clean startup proportional to the WAL, not the repo.
            if (!deletableObjects.isEmpty()) {
                Set<String> reachable = collectReachableLocked();
                for (String hash : deletableObjects) {
                    if (!reachable.contains(hash)) {
                        objectStore.delete(hash);
                    }
                }
            }

            // Only clear the log when every ref rollback succeeded. If one failed, the record
            // stays so the next startup can retry instead of silently losing the undo.
            if (rollbackComplete) {
                truncateResolvedWal(recordsBefore, bytesBefore, rolledBack, startNanos);
            } else {
                System.err.println("WAL recovery left the log intact because rollback was incomplete");
            }
            return rolledBack;
        }
    }

    // ==================== Checkpointing ====================

    /**
     * Compacts committed transaction history out of the WAL.
     *
     * <p>The operation is synchronous and may briefly block {@link #begin()} while the compacted
     * file is forced and atomically renamed. It refuses to modify the log if the log is malformed;
     * callers can retry after repair instead of silently losing rollback information.</p>
     *
     * @return counts and byte sizes describing the compaction
     * @throws WALCorruptedException if the log is structurally corrupt or ends with a partial record
     * @throws WALStorageException   if the log cannot be read or the atomic replace fails
     */
    public CheckpointResult checkpoint() {
        return checkpoint(CheckpointReason.MANUAL);
    }

    private CheckpointResult checkpoint(CheckpointReason reason) {
        long startNanos = System.nanoTime();

        synchronized (walLock) {
            PathUtils.ensureDirectoryExists(walPath.getParent());
            if (!Files.exists(walPath)) {
                return new CheckpointResult(reason, 0, 0, 0, 0, 0, 0,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            }

            try {
                long bytesBefore = Files.size(walPath);
                // Checkpoints never repair: a tail that recovery could truncate is still a
                // reason to leave the log untouched until startup. This also makes a running
                // server fail closed on corruption instead of silently discarding records.
                WalParser.ParsedWal scan = WalParser.parse(walPath, false);
                Set<String> retained = scan.retainedTransactionIds();

                long recordsAfter;
                long bytesAfter;
                if (retained.isEmpty()) {
                    bytesAfter = replaceWalWithEmpty();
                    recordsAfter = 0;
                } else {
                    RewriteResult rewritten = rewriteRetained(retained);
                    recordsAfter = rewritten.records();
                    bytesAfter = rewritten.bytes();
                }

                CheckpointResult result = new CheckpointResult(
                        reason,
                        scan.validRecords(),
                        recordsAfter,
                        bytesBefore,
                        bytesAfter,
                        retained.size(),
                        scan.committedTransactions(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                rememberCheckpoint(result);
                return result;
            } catch (IOException e) {
                throw new WALStorageException("WAL checkpoint failed", e);
            }
        }
    }

    /**
     * Starts a daemon scheduler that compacts the WAL at a fixed interval. Calling this again
     * while a scheduler is already running is a no-op. The first run happens after one interval.
     *
     * @param interval positive delay between checkpoint attempts
     */
    public synchronized void startPeriodicCheckpointing(Duration interval) {
        if (interval == null || interval.isZero() || interval.isNegative()) {
            throw new IllegalArgumentException("Checkpoint interval must be positive");
        }
        if (checkpointTask != null && !checkpointTask.isCancelled()) {
            return;
        }

        long delayMillis = Math.max(1, interval.toMillis());
        checkpointScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "minigit-wal-checkpoint");
            thread.setDaemon(true);
            return thread;
        });
        checkpointTask = checkpointScheduler.scheduleWithFixedDelay(() -> {
            try {
                checkpoint(CheckpointReason.PERIODIC);
            } catch (RuntimeException e) {
                // A malformed WAL or a transient filesystem failure must not kill the scheduler;
                // the next run retries, and the old WAL remains authoritative in the meantime.
                System.err.println("Periodic WAL checkpoint failed: " + e.getMessage());
            }
        }, delayMillis, delayMillis, TimeUnit.MILLISECONDS);
    }

    /** Stops the periodic scheduler, if any, and waits briefly for a running checkpoint. */
    public synchronized void stopPeriodicCheckpointing() {
        if (checkpointTask != null) {
            checkpointTask.cancel(false);
            checkpointTask = null;
        }
        if (checkpointScheduler != null) {
            // Do not interrupt an in-flight checkpoint: force/atomic-move would be aborted with
            // ClosedByInterruptException. Cancel future runs, then let the current one finish.
            checkpointScheduler.shutdown();
            try {
                if (!checkpointScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                    checkpointScheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                checkpointScheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
            checkpointScheduler = null;
        }
    }

    /**
     * After recovery has rolled back every pending transaction, no WAL record is needed. Clearing
     * the log makes the next startup O(1) instead of replaying already-resolved history.
     */
    private void truncateResolvedWal(long recordsBefore, long bytesBefore, int rolledBack,
                                     long startNanos) {
        try {
            long bytesAfter = replaceWalWithEmpty();
            CheckpointResult result = new CheckpointResult(
                    CheckpointReason.RECOVERY,
                    recordsBefore,
                    0,
                    bytesBefore,
                    bytesAfter,
                    0,
                    rolledBack,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            rememberCheckpoint(result);
        } catch (IOException e) {
            // The rollback itself succeeded, so consistency is preserved. Leaving the log in
            // place is safe because recovery is idempotent; only the startup-time bound suffers.
            System.err.println("WAL recovery truncation failed: " + e.getMessage());
        }
    }

    private void rememberCheckpoint(CheckpointResult result) {
        lastCheckpoint = result;
        checkpointSequence.incrementAndGet();
        writeCheckpointMetadata(result);
    }

    // ==================== WAL checkpoint internals ====================

    private RewriteResult rewriteRetained(Set<String> retained) throws IOException {
        Path temp = checkpointTempPath();
        long records = 0;

        try {
            try (BufferedReader reader = Files.newBufferedReader(walPath, StandardCharsets.UTF_8);
                 BufferedWriter writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8,
                         StandardOpenOption.CREATE,
                         StandardOpenOption.TRUNCATE_EXISTING,
                         StandardOpenOption.WRITE)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    String[] parts = trimmed.split("\\s+", 3);
                    if (retained.contains(parts[1])) {
                        writer.write(trimmed);
                        writer.write('\n');
                        records++;
                    }
                }
            }

            forceFile(temp);
            moveAtomically(temp, walPath);
            return new RewriteResult(records, Files.size(walPath));
        } finally {
            deleteQuietly(temp);
        }
    }

    private long replaceWalWithEmpty() throws IOException {
        Path temp = checkpointTempPath();
        try {
            try (OutputStream ignored = Files.newOutputStream(temp,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)) {
                // Deliberately empty: no transaction needs recovery after this point.
            }
            forceFile(temp);
            moveAtomically(temp, walPath);
            return Files.size(walPath);
        } finally {
            deleteQuietly(temp);
        }
    }

    private void writeCheckpointMetadata(CheckpointResult result) {
        Path metadata = getCheckpointMetadataPath();
        Path temp = metadataTempPath();
        try {
            Properties properties = new Properties();
            properties.setProperty("version", "1");
            properties.setProperty("sequence", Long.toString(checkpointSequence.get()));
            properties.setProperty("reason", result.reason().name());
            properties.setProperty("checkpointed_at", Instant.now().toString());
            properties.setProperty("records_before", Long.toString(result.recordsBefore()));
            properties.setProperty("records_after", Long.toString(result.recordsAfter()));
            properties.setProperty("bytes_before", Long.toString(result.bytesBefore()));
            properties.setProperty("bytes_after", Long.toString(result.bytesAfter()));
            properties.setProperty("transactions_retained",
                    Integer.toString(result.transactionsRetained()));
            properties.setProperty("transactions_removed",
                    Integer.toString(result.transactionsRemoved()));
            properties.setProperty("duration_ms", Long.toString(result.durationMillis()));

            try (OutputStream out = Files.newOutputStream(temp,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)) {
                properties.store(out, "Mini-Git WAL checkpoint metadata (advisory)");
            }
            forceFile(temp);
            try {
                Files.move(temp, metadata,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                // Metadata is advisory; a non-atomic replace is acceptable here.
                Files.move(temp, metadata, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("Could not write checkpoint metadata: " + e);
        } finally {
            deleteQuietly(temp);
        }
    }

    private Path checkpointTempPath() {
        return walPath.resolveSibling(CHECKPOINT_TMP_FILE);
    }

    private Path metadataTempPath() {
        return walPath.resolveSibling(METADATA_TMP_FILE);
    }

    private static void forceFile(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            throw new IOException("Atomic WAL replacement is not supported for " + target, e);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // A leftover temp file is harmless and is removed on the next initialize/checkpoint.
        }
    }

    private record RewriteResult(long records, long bytes) {
    }

    // ==================== Reachability / GC ====================

    /**
     * Lists every stored object NOT reachable from any ref.
     */
    public List<String> findOrphans() {
        try (RepositoryLockManager.LockHandle ignored = lockManager.acquireReadLock()) {
            return findOrphansLocked();
        }
    }

    private List<String> findOrphansLocked() {
        Set<String> all = new HashSet<>(objectStore.listAllHashes());
        all.removeAll(collectReachableLocked());
        return new ArrayList<>(all);
    }

    /**
     * Deletes all unreachable objects. Takes the exclusive repository write lock, so it waits
     * for every active transaction to commit/abort and blocks new transactions until the sweep
     * finishes.
     *
     * @return number of deleted objects
     */
    public int garbageCollect() {
        try (RepositoryLockManager.LockHandle ignored = lockManager.acquireWriteLock()) {
            return garbageCollectLocked();
        }
    }

    private int garbageCollectLocked() {
        int deleted = 0;
        for (String hash : findOrphansLocked()) {
            if (objectStore.delete(hash)) {
                deleted++;
            }
        }
        return deleted;
    }

    /**
     * Walks the object graph starting at every direct ref target.
     * Commit objects contribute their tree and parents; tree objects contribute their entries.
     */
    public Set<String> collectReachable() {
        try (RepositoryLockManager.LockHandle ignored = lockManager.acquireReadLock()) {
            return collectReachableLocked();
        }
    }

    private Set<String> collectReachableLocked() {
        Set<String> visited = new HashSet<>();
        for (minigit.model.Ref ref : refManager.listRefs()) {
            if (ref.isDirect()) {
                markReachable(ref.getTarget().toLowerCase(), visited);
            }
        }
        return visited;
    }

    private void markReachable(String hash, Set<String> visited) {
        if (hash == null || !visited.add(hash)) {
            return;
        }
        GitObject obj = objectStore.retrieve(hash);
        if (obj == null) {
            return; // dangling pointer (e.g. test fixtures) — nothing more to traverse
        }
        if (obj.getType() == ObjectType.COMMIT) {
            var commit = minigit.model.Commit.parse(obj.getContent());
            markReachable(commit.getTreeHash(), visited);
            if (commit.getParentHash() != null) {
                markReachable(commit.getParentHash(), visited);
            }
        } else if (obj.getType() == ObjectType.TREE) {
            for (int offset = 0; offset < obj.getContent().length; ) {
                TreeEntry entry = TreeEntry.parse(obj.getContent(), offset);
                markReachable(entry.getHash(), visited);
                offset += entry.getSerializedSize();
            }
        }
        // BLOBs are leaves.
    }

    // ==================== WAL plumbing ====================

    private void append(String line) {
        synchronized (walLock) {
            try {
                PathUtils.ensureDirectoryExists(walPath.getParent());
                try (FileChannel ch = FileChannel.open(walPath,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                    ByteBuffer buffer = ByteBuffer.wrap((line + "\n").getBytes(StandardCharsets.UTF_8));
                    while (buffer.hasRemaining()) {
                        ch.write(buffer);
                    }
                    ch.force(false); // durability barrier — survive process kill
                }
            } catch (IOException e) {
                throw new RuntimeException("WAL append failed", e);
            }
        }
    }
}
