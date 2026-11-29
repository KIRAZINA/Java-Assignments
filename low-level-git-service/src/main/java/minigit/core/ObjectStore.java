package minigit.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.util.PathUtils;
import minigit.util.Sha1Hasher;
import minigit.util.StreamingSha1Hasher;

/**
 * Handles storage and retrieval of Git objects using content-addressable storage.
 * Objects are stored in .mini-git/objects/ab/cdef1234... format.
 *
 * <h2>Per-object locking (Task 4)</h2>
 * <p>Two threads writing the <em>same</em> object concurrently would otherwise race through the
 * exists-check / temp-write / move sequence and could observe a half-written file. We guard each
 * hash with its own monitor obtained from a {@link ConcurrentHashMap} — this is classic
 * <em>lock striping by key</em>: writes to different hashes proceed fully in parallel, only
 * writers of the identical hash serialize. All operations also take the repository's shared
 * read lock, so a concurrent GC write lock cannot unlink a file while a reader is using it;
 * reads still proceed in parallel with one another.</p>
 *
 * <h2>Streaming ingestion (Task 2)</h2>
 * <p>{@link #storeBlobStreaming(InputStream, long)} never materializes the payload in memory:
 * it spools the upload into a temp file in 64&nbsp;KB chunks while counting bytes, then folds
 * the fixed header plus the temp-file contents through an incremental SHA-1 digest. Memory use
 * is bounded by the chunk size no matter how large the upload is.</p>
 */
public class ObjectStore {

    private final Path gitRoot;
    private final Path objectsDir;
    /** Shared metrics; each standalone store gets a private instance so tests stay isolated. */
    private final StorageMetrics metrics;
    /** Per-hash lock striping map (Task 4). */
    private final ConcurrentHashMap<String, Object> objectLocks = new ConcurrentHashMap<>();
    /** Shared repository barrier: object writes/reads are readers, GC is the writer. */
    private final RepositoryLockManager lockManager;

    /**
     * Creates an ObjectStore for the given repository.
     *
     * @param gitRoot the root directory of the git repository
     */
    public ObjectStore(Path gitRoot) {
        this(gitRoot, new StorageMetrics());
    }

    /**
     * Creates an ObjectStore that reports into a shared metrics registry.
     *
     * @param gitRoot the root directory of the git repository
     * @param metrics shared metrics collector
     */
    public ObjectStore(Path gitRoot, StorageMetrics metrics) {
        this(gitRoot, metrics, new RepositoryLockManager());
    }

    /**
     * Creates an ObjectStore sharing the repository-wide read/write barrier.
     *
     * @param gitRoot     repository root
     * @param metrics     shared metrics collector
     * @param lockManager barrier shared with the ref manager, transactions, and GC
     */
    public ObjectStore(Path gitRoot, StorageMetrics metrics, RepositoryLockManager lockManager) {
        this.gitRoot = java.util.Objects.requireNonNull(gitRoot, "gitRoot");
        this.objectsDir = gitRoot.resolve(".mini-git").resolve("objects");
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.lockManager = java.util.Objects.requireNonNull(lockManager, "lockManager");
    }

    /** @return the shared repository lock manager. */
    public RepositoryLockManager getLockManager() {
        return lockManager;
    }

    public StorageMetrics getMetrics() {
        return metrics;
    }

    private Object lockFor(String hash) {
        // computeIfAbsent guarantees every writer for one hash observes the same monitor.
        return objectLocks.computeIfAbsent(hash, k -> new Object());
    }

    /**
     * Stores a Git object in the object store.
     *
     * @param object the Git object to store
     * @throws RuntimeException if storage fails
     */
    public void store(GitObject object) {
        try (RepositoryLockManager.LockHandle ignored = lockManager.acquireReadLock()) {
            storeLocked(object);
        }
    }

    private void storeLocked(GitObject object) {
        String hash = object.getHash();
        Path objectPath = PathUtils.getObjectPath(gitRoot, hash);

        // Ensure parent directory exists (idempotent, safe for concurrent use)
        PathUtils.ensureParentExists(objectPath);

        byte[] serializedData = object.serialize();

        // Task 4: only writers of the SAME hash contend; different hashes run in parallel.
        synchronized (lockFor(hash)) {
            try {
                if (Files.exists(objectPath)) {
                    byte[] existing = Files.readAllBytes(objectPath);
                    if (!Arrays.equals(existing, serializedData)) {
                        throw new HashCollisionException(
                            "Hash collision detected for object: " + hash);
                    }
                    return; // Object already stored and identical — nothing to do
                }

                // Atomic write via temp-file + move to avoid TOCTOU race condition.
                Path tempPath = objectPath.getParent()
                        .resolve(objectPath.getFileName().toString() + ".tmp");
                try {
                    Files.write(tempPath, serializedData);
                    Files.move(tempPath, objectPath,
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    try { Files.deleteIfExists(tempPath); } catch (IOException ignored) {}
                }

                metrics.recordObjectStored();
            } catch (HashCollisionException e) {
                throw e; // re-throw without wrapping
            } catch (IOException e) {
                throw new RuntimeException("Failed to store object " + hash, e);
            }
        }
    }

    /**
     * Streams a blob upload to disk without ever holding the full content in memory (Task 2).
     *
     * <p>Because the Git object header embeds the size ({@code "blob <size>\0"}), which is only
     * known after the whole body has been consumed, we do a two-phase pass over a temp file:
     * spool the body chunk-by-chunk, then feed header + spooled bytes through an incremental
     * digest. Peak heap usage equals {@link StreamingSha1Hasher#CHUNK_SIZE}, not the upload size.</p>
     *
     * @param body     raw blob content stream (fully consumed, not closed)
     * @param maxBytes rejection threshold for oversized uploads
     * @return the SHA-1 hash of the stored blob
     * @throws IOException              if reading/writing fails
     * @throws IllegalArgumentException if the upload exceeds maxBytes
     */
    public String storeBlobStreaming(InputStream body, long maxBytes) throws IOException {
        try (RepositoryLockManager.LockHandle ignored = lockManager.acquireReadLock()) {
            return storeBlobStreamingLocked(body, maxBytes);
        }
    }

    private String storeBlobStreamingLocked(InputStream body, long maxBytes) throws IOException {
        PathUtils.ensureDirectoryExists(objectsDir);
        Path temp = Files.createTempFile(objectsDir, "upload-", ".tmp");
        long size = 0;
        try {
            // Phase 1: spool to disk while counting bytes.
            try (OutputStream out = Files.newOutputStream(temp)) {
                byte[] buf = new byte[StreamingSha1Hasher.CHUNK_SIZE];
                int n;
                while ((n = body.read(buf)) != -1) {
                    size += n;
                    if (size > maxBytes) {
                        throw new IllegalArgumentException("Object too large (max " + maxBytes + " bytes)");
                    }
                    out.write(buf, 0, n);
                }
            }

            // Phase 2: incremental SHA-1 over "<type> <size>\0" + streamed content.
            var digest = StreamingSha1Hasher.newDigest();
            String typeHeader = ObjectType.BLOB.getTypeString() + " ";
            StreamingSha1Hasher.update(digest,
                    typeHeader.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0,
                    typeHeader.length());
            StreamingSha1Hasher.update(digest,
                    Long.toString(size).getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0,
                    Long.toString(size).length());
            digest.update((byte) 0);
            try (InputStream in = Files.newInputStream(temp)) {
                byte[] buf = new byte[StreamingSha1Hasher.CHUNK_SIZE];
                int n;
                while ((n = in.read(buf)) != -1) {
                    digest.update(buf, 0, n);
                }
            }
            String hash = Sha1Hasher.toHex(digest.digest());

            // Phase 3: publish atomically under the per-hash lock. The on-disk format is the
            // full "<type> <size>\0<content>" object, so assemble it by streaming the spooled
            // body behind the header — still no whole-object buffer.
            Path objectPath = PathUtils.getObjectPath(gitRoot, hash);
            PathUtils.ensureParentExists(objectPath);
            byte[] headerBytes = (typeHeader + size + "\0")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            synchronized (lockFor(hash)) {
                if (!Files.exists(objectPath)) {
                    Path objectTmp = Files.createTempFile(objectsDir, "object-", ".tmp");
                    try {
                        try (OutputStream out = Files.newOutputStream(objectTmp)) {
                            out.write(headerBytes);
                            Files.copy(temp, out);
                        }
                        Files.move(objectTmp, objectPath,
                                StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                        metrics.recordObjectStored();
                    } finally {
                        try { Files.deleteIfExists(objectTmp); } catch (IOException ignored) {}
                    }
                }
            }
            return hash;
        } finally {
            try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
        }
    }

    /**
     * Retrieves a Git object by its hash.
     * After parsing, recomputes the SHA-1 from the stored bytes and compares it with the
     * requested hash — a mismatch means on-disk corruption or tampering.
     *
     * @param hash the SHA-1 hash of the object
     * @return the Git object, or null if not found
     * @throws RuntimeException if retrieval or integrity check fails
     */
    public GitObject retrieve(String hash) {
        return lockManager.withReadLock(() -> retrieveLocked(hash));
    }

    private GitObject retrieveLocked(String hash) {
        if (!Sha1Hasher.isValidHash(hash)) {
            return null;
        }

        Path objectPath = PathUtils.getObjectPath(gitRoot, hash);
        if (!objectPath.toFile().exists()) {
            return null;
        }

        try {
            byte[] data = Files.readAllBytes(objectPath);
            GitObject parsed = GitObject.parse(data);

            if (!parsed.getHash().equals(hash)) {
                throw new RuntimeException(
                    "Object corruption detected: requested hash=" + hash
                    + ", recomputed hash=" + parsed.getHash());
            }

            return parsed;
        } catch (RuntimeException e) {
            throw e; // preserve RuntimeException (incl. corruption) as-is
        } catch (IOException e) {
            throw new RuntimeException("Failed to retrieve object " + hash, e);
        }
    }

    /**
     * Checks if an object exists in the store.
     */
    public boolean exists(String hash) {
        return lockManager.withReadLock(() -> {
            if (!Sha1Hasher.isValidHash(hash)) {
                return false;
            }
            return PathUtils.getObjectPath(gitRoot, hash).toFile().exists();
        });
    }

    /**
     * Deletes an object from the store.
     *
     * @return true if the object was deleted, false if it didn't exist
     */
    public boolean delete(String hash) {
        return lockManager.withReadLock(() -> deleteLocked(hash));
    }

    private boolean deleteLocked(String hash) {
        if (!Sha1Hasher.isValidHash(hash)) {
            return false;
        }
        synchronized (lockFor(hash)) {
            try {
                return Files.deleteIfExists(PathUtils.getObjectPath(gitRoot, hash));
            } catch (IOException e) {
                throw new RuntimeException("Failed to delete object " + hash, e);
            }
        }
    }

    /**
     * Gets the raw bytes of an object.
     *
     * @return the raw object bytes, or null if not found
     */
    public byte[] getRawBytes(String hash) {
        return lockManager.withReadLock(() -> getRawBytesLocked(hash));
    }

    private byte[] getRawBytesLocked(String hash) {
        if (!Sha1Hasher.isValidHash(hash)) {
            return null;
        }

        Path objectPath = PathUtils.getObjectPath(gitRoot, hash);

        if (!Files.exists(objectPath)) {
            return null;
        }

        try {
            return Files.readAllBytes(objectPath);
        } catch (IOException e) {
            throw new RuntimeException("Failed to read raw bytes for object " + hash, e);
        }
    }

    /**
     * Stores raw object bytes and returns the hash.
     */
    public String storeRaw(byte[] data) {
        GitObject object = GitObject.parse(data);
        store(object);
        return object.getHash();
    }

    /**
     * Initializes the object store directory structure.
     */
    public void initialize() {
        PathUtils.ensureDirectoryExists(objectsDir);
    }

    /**
     * Lists the hash of every object currently stored (used by reachability/GC).
     *
     * @return list of 40-character hex hashes
     */
    public List<String> listAllHashes() {
        return lockManager.withReadLock(this::listAllHashesLocked);
    }

    private List<String> listAllHashesLocked() {
        List<String> hashes = new ArrayList<>();
        if (!Files.exists(objectsDir)) {
            return hashes;
        }
        try (var walk = Files.walk(objectsDir)) {
            walk.filter(Files::isRegularFile)
                .forEach(p -> {
                    String dir = p.getParent().getFileName().toString();
                    String file = p.getFileName().toString();
                    if (dir.length() == 2 && file.length() == 38) {
                        hashes.add(dir + file);
                    }
                });
        } catch (IOException e) {
            throw new RuntimeException("Failed to list objects", e);
        }
        return hashes;
    }

    /**
     * Aggregate storage analytics served by GET /stats.
     *
     * @param count       number of objects
     * @param totalBytes  sum of all object file sizes
     * @param averageBytes totalBytes / count (0 when empty)
     * @param largestBytes size of the largest object (0 when empty)
     * @param largestHash hash of the largest object (null when empty)
     */
    public record StorageAnalytics(long count, long totalBytes, long averageBytes,
                                   long largestBytes, String largestHash) {
    }

    /**
     * Computes storage analytics by walking the objects directory once.
     */
    public StorageAnalytics analyze() {
        return lockManager.withReadLock(this::analyzeLocked);
    }

    private StorageAnalytics analyzeLocked() {
        long count = 0;
        long total = 0;
        long largest = 0;
        String largestHash = null;
        if (Files.exists(objectsDir)) {
            try (var walk = Files.walk(objectsDir)) {
                var it = walk.filter(Files::isRegularFile).iterator();
                while (it.hasNext()) {
                    Path p = it.next();
                    long size = Files.size(p);
                    count++;
                    total += size;
                    if (size > largest) {
                        largest = size;
                        largestHash = p.getParent().getFileName().toString()
                                + p.getFileName().toString();
                    }
                }
            } catch (IOException e) {
                throw new RuntimeException("Failed to analyze objects", e);
            }
        }
        long avg = count == 0 ? 0 : total / count;
        return new StorageAnalytics(count, total, avg, largest, largestHash);
    }

    /**
     * Gets the total number of objects in the store.
     */
    public int getObjectCount() {
        return (int) analyze().count();
    }

    /**
     * Validates integrity of all stored objects.
     *
     * @return count of objects failing either format or structural checks
     */
    public int validateIntegrity() {
        return lockManager.withReadLock(this::validateIntegrityLocked);
    }

    private int validateIntegrityLocked() {
        if (!Files.exists(objectsDir)) {
            return 0;
        }

        java.util.concurrent.atomic.AtomicInteger invalidCount = new java.util.concurrent.atomic.AtomicInteger(0);

        try {
            Files.walk(objectsDir)
                    .filter(Files::isRegularFile)
                    .forEach(objectPath -> {
                        try {
                            byte[] data = Files.readAllBytes(objectPath);
                            GitObject parsed = GitObject.parse(data);
                            String expectedHash =
                                    objectPath.getParent().getFileName().toString()
                                    + objectPath.getFileName().toString();
                            if (!parsed.getHash().equals(expectedHash)) {
                                invalidCount.incrementAndGet();
                            }
                        } catch (Exception e) {
                            invalidCount.incrementAndGet();
                        }
                    });
        } catch (IOException e) {
            throw new RuntimeException("Failed to validate object store", e);
        }

        return invalidCount.get();
    }
}
