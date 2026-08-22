package minigit.core;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.model.TreeEntry;
import minigit.util.PathUtils;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
 *   BEGIN &lt;txid&gt;
 *   WRITE_OBJECT &lt;hash&gt;              # intent to create this object
 *   UPDATE_REF &lt;ref&gt; &lt;old|-&gt; &lt;new&gt;   # intent to move this ref ( "-" = ref did not exist )
 *   COMMIT &lt;txid&gt;                    # success barrier
 * </pre>
 *
 * <p>Every append goes through {@link FileChannel#force(boolean)} so the record survives process
 * death the way an fsync'd database log does.</p>
 *
 * <h2>Recovery</h2>
 * <p>{@link #recover()} scans the log at startup. Transactions with BEGIN but no COMMIT are
 * rolled back: refs mentioned in their UPDATE_REF records are restored to their old value
 * (only if they still carry the new value — CAS-style, never clobbering concurrent work), and
 * objects written by the failed transaction that are NOT reachable from any surviving ref are
 * deleted.</p>
 *
 * <h2>Garbage collection</h2>
 * <p>{@link #findOrphans()} / {@link #garbageCollect()} implement Git's reachability analysis:
 * starting from every direct ref target we walk commit → parent links and tree → entry links,
 * marking every object we can touch. Anything in the object directory the walk never marks is
 * unreachable and safe to delete.</p>
 */
public class TransactionManager {

    private final Path gitRoot;
    private final Path walPath;
    private final ObjectStore objectStore;
    private final RefManager refManager;

    /** Serializes all WAL appends; a single log file must not interleave partial lines. */
    private final Object walLock = new Object();
    /** Monotonic transaction id source. */
    private long txCounter = 0;

    public TransactionManager(Path gitRoot, ObjectStore objectStore, RefManager refManager) {
        this.gitRoot = gitRoot;
        this.walPath = gitRoot.resolve(".mini-git").resolve("transactions").resolve("wal.log");
        this.objectStore = objectStore;
        this.refManager = refManager;
    }

    /** Ensures the transactions directory exists. Called by {@code Repository.initialize()}. */
    public void initialize() {
        PathUtils.ensureDirectoryExists(walPath.getParent());
    }

    public Path getWalPath() {
        return walPath;
    }

    // ==================== Transaction API ====================

    /**
     * Begins a new transaction by durably appending its BEGIN record.
     */
    public Transaction begin() {
        String id = "tx-" + System.nanoTime() + "-" + (++txCounter);
        append("BEGIN " + id);
        return new Transaction(id);
    }

    /**
     * A unit of work covering object writes plus the ref updates that publish them.
     * Use try-with-resources: closing without committing aborts the transaction, which makes
     * it eligible for rollback on the next recovery scan.
     */
    public class Transaction implements AutoCloseable {

        final String id;
        boolean committed = false;
        boolean aborted = false;

        final List<String> writtenObjects = new ArrayList<>();
        final List<RefUpdate> refUpdates = new ArrayList<>();

        Transaction(String id) {
            this.id = id;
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
            append("COMMIT " + id);
            committed = true;
        }

        /** Explicit rollback marker (recovery then skips it). */
        public void abort() {
            if (!committed) {
                append("ABORT " + id);
                aborted = true;
            }
        }

        @Override
        public void close() {
            if (!committed && !aborted) {
                abort();
            }
        }
    }

    record RefUpdate(String refName, String oldHash, String newHash) {
    }

    // ==================== Recovery ====================

    /**
     * Replays the WAL, rolling back any transaction that has no COMMIT/ABORT record.
     *
     * @return number of uncommitted transactions rolled back
     */
    public int recover() {
        Map<String, List<String[]>> pending = new HashMap<>(); // txid -> raw records

        synchronized (walLock) {
            if (!Files.exists(walPath)) {
                return 0;
            }
            try {
                for (String line : Files.readAllLines(walPath, StandardCharsets.UTF_8)) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length == 0 || parts[0].isEmpty()) {
                        continue;
                    }
                    switch (parts[0]) {
                        case "BEGIN" -> pending.put(parts[1], new ArrayList<>());
                        case "COMMIT" -> pending.remove(parts[1]);
                        default -> {
                            // WRITE_OBJECT / UPDATE_REF / ABORT — everything without a COMMIT
                            // record stays pending and is rolled back below. An explicit ABORT
                            // is a request to undo, not a success barrier.
                            List<String[]> recs = pending.get(parts[1]);
                            if (recs != null) {
                                recs.add(parts);
                            }
                        }
                    }
                }
            } catch (IOException e) {
                throw new RuntimeException("Failed reading WAL during recovery", e);
            }
        }

        int rolledBack = 0;
        Set<String> deletableObjects = new HashSet<>();
        List<RefUpdate> refUndos = new ArrayList<>();

        for (Map.Entry<String, List<String[]>> e : pending.entrySet()) {
            rolledBack++;
            for (String[] rec : e.getValue()) {
                if ("WRITE_OBJECT".equals(rec[0]) && rec.length >= 3) {
                    deletableObjects.add(rec[2]);
                } else if ("UPDATE_REF".equals(rec[0]) && rec.length >= 5) {
                    String oldHash = "-".equals(rec[3]) ? null : rec[3];
                    refUndos.add(new RefUpdate(rec[2], rec[4], oldHash)); // reversed direction
                }
            }
        }

        // Undo refs first (CAS-guarded: only if still carrying the failed tx's value).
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
            } catch (RuntimeException ignored) {
                // Ref already gone / renamed — nothing to undo.
            }
        }

        // Then delete orphaned objects from failed writes (never reachable ones).
        Set<String> reachable = collectReachable();
        for (String hash : deletableObjects) {
            if (!reachable.contains(hash)) {
                objectStore.delete(hash);
            }
        }

        return rolledBack;
    }

    // ==================== Reachability / GC ====================

    /**
     * Lists every stored object NOT reachable from any ref.
     */
    public List<String> findOrphans() {
        Set<String> all = new HashSet<>(objectStore.listAllHashes());
        all.removeAll(collectReachable());
        return new ArrayList<>(all);
    }

    /**
     * Deletes all unreachable objects.
     *
     * @return number of deleted objects
     */
    public int garbageCollect() {
        int deleted = 0;
        for (String hash : findOrphans()) {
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
                    ch.write(java.nio.ByteBuffer.wrap((line + "\n").getBytes(StandardCharsets.UTF_8)));
                    ch.force(false); // durability barrier — survive process kill
                }
            } catch (IOException e) {
                throw new RuntimeException("WAL append failed", e);
            }
        }
    }
}
