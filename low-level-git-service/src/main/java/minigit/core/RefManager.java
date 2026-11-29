package minigit.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import minigit.model.Ref;
import minigit.util.PathUtils;
import minigit.util.Sha1Hasher;

/**
 * Manages Git references (refs) including HEAD and branch references.
 * References are stored as plain text files in .mini-git/refs/ and .mini-git/HEAD.
 *
 * <h2>Atomic ref updates (Task 4)</h2>
 * <p>Refs are the mutable part of an otherwise immutable object database, so they are exactly
 * where concurrent clients collide — two developers pushing the same branch is the classic
 * lost-update race. {@link #updateRefIfCurrent(String, String, String)} implements
 * <strong>optimistic concurrency control</strong> on top of an OS-level advisory lock:</p>
 * <ol>
 *   <li>{@code FileChannel.lock()} takes an exclusive {@link FileLock} on the ref file,</li>
 *   <li>the current value is read <em>inside</em> the lock (no TOCTOU window),</li>
 *   <li>the write only happens when the value still equals the caller's expectation,</li>
 *   <li>the lock is released in a finally/close block.</li>
 * </ol>
 * This mirrors what real Git does with {@code refs/heads/*} lockfiles
 * ({@code .lock} suffix + rename) and what CAS loops do inside databases.
 *
 * <p>Ref operations hold the repository's shared read lock. A GC write lock therefore waits for
 * in-flight ref changes and prevents new changes from racing the reachability snapshot.</p>
 */
public class RefManager {

    private final Path gitRoot;
    private final Path refsDir;
    private final Path headPath;
    private final StorageMetrics metrics;
    /**
     * Per-ref in-JVM monitors. Java {@link FileLock}s are held on behalf of the whole JVM, so a
     * second thread calling {@code lock()} on the same file would throw
     * {@link java.nio.channels.OverlappingFileLockException}. We serialize same-ref writers with
     * a striped monitor first; the OS-level lock beneath still guards against other processes.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> refLocks =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Shared repository barrier: ref writes/reads are readers, GC is the writer. */
    private final RepositoryLockManager lockManager;

    /**
     * Creates a RefManager for the given repository.
     *
     * @param gitRoot the root directory of the git repository
     */
    public RefManager(Path gitRoot) {
        this(gitRoot, new StorageMetrics());
    }

    /**
     * Creates a RefManager that reports into a shared metrics registry.
     */
    public RefManager(Path gitRoot, StorageMetrics metrics) {
        this(gitRoot, metrics, new RepositoryLockManager());
    }

    /**
     * Creates a RefManager sharing the repository-wide read/write barrier.
     *
     * @param gitRoot     repository root
     * @param metrics     shared metrics collector
     * @param lockManager barrier shared with the object store, transactions, and GC
     */
    public RefManager(Path gitRoot, StorageMetrics metrics, RepositoryLockManager lockManager) {
        this.gitRoot = java.util.Objects.requireNonNull(gitRoot, "gitRoot");
        this.refsDir = gitRoot.resolve(".mini-git").resolve("refs");
        this.headPath = gitRoot.resolve(".mini-git").resolve("HEAD");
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

    /**
     * Stores a reference.
     *
     * @param ref the reference to store
     * @throws RuntimeException if storage fails
     */
    public void storeRef(Ref ref) {
        try (RepositoryLockManager.LockHandle ignored = lockManager.acquireReadLock()) {
            storeRefLocked(ref);
        }
    }

    private void storeRefLocked(Ref ref) {
        String normalizedName = normalizeRefName(ref.getName());
        if (!PathUtils.isValidRefName(normalizedName)) {
            throw new IllegalArgumentException("Invalid ref name: " + ref.getName());
        }

        Path refPath = PathUtils.getRefPath(gitRoot, normalizedName);
        PathUtils.ensureParentExists(refPath);

        try {
            String content = ref.serialize();
            Files.write(refPath, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            metrics.recordRefUpdated();
        } catch (IOException e) {
            throw new RuntimeException("Failed to store ref: " + normalizedName, e);
        }
    }

    /**
     * Atomically updates a direct ref only if its current value still equals
     * {@code expectedOldHash} (compare-and-swap). Uses {@link FileLock} so the read-compare-write
     * sequence cannot interleave with another process or thread.
     *
     * @param refName          normalized ref name ("heads/main") or "HEAD"
     * @param expectedOldHash  value the caller believes is current; pass null to require that
     *                         the ref does not exist yet (creation)
     * @param newHash          the new commit hash to store
     * @return true if the swap happened, false if the current value differed
     * @throws IllegalArgumentException if the ref name or hash is invalid
     */
    public boolean updateRefIfCurrent(String refName, String expectedOldHash, String newHash) {
        try (RepositoryLockManager.LockHandle ignored = lockManager.acquireReadLock()) {
            return updateRefIfCurrentLocked(refName, expectedOldHash, newHash);
        }
    }

    private boolean updateRefIfCurrentLocked(String refName, String expectedOldHash, String newHash) {
        // Git's wire protocol always uses fully-qualified names ("refs/heads/main"); normalize
        // so CAS updates land on the same files every other code path reads.
        String normalized = normalizeRefName(refName);
        if (!PathUtils.isValidRefName(normalized)) {
            throw new IllegalArgumentException("Invalid ref name: " + refName);
        }
        if (!Sha1Hasher.isValidHash(newHash)) {
            throw new IllegalArgumentException("Invalid target hash: " + newHash);
        }

        Path refPath = PathUtils.getRefPath(gitRoot, normalized);
        PathUtils.ensureParentExists(refPath);
        Object monitor = refLocks.computeIfAbsent(refPath.toString(), k -> new Object());

        synchronized (monitor) {
            try (
                RandomAccessFileHolder holder = new RandomAccessFileHolder(refPath);
                FileLock lock = holder.channel.lock(0, Long.MAX_VALUE, false);
            ) {
                String current = null;
                if (holder.file.length() > 0) {
                    byte[] buf = new byte[(int) holder.file.length()];
                    holder.file.seek(0);
                    holder.file.readFully(buf);
                    current = new String(buf, java.nio.charset.StandardCharsets.UTF_8).trim();
                    // A symbolic HEAD has no comparable hash target for CAS purposes.
                    if (current.startsWith("ref: ")) {
                        return false;
                    }
                }

                boolean matches = (expectedOldHash == null && current == null)
                        || (expectedOldHash != null && expectedOldHash.equalsIgnoreCase(current));
                if (!matches) {
                    return false;
                }

                // All JVM writers for this ref are serialized by the monitor above; the OS lock
                // additionally excludes other processes. force() makes the swap durable.
                holder.file.setLength(0);
                holder.file.seek(0);
                holder.file.write(newHash.toLowerCase().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                holder.channel.force(true);
                metrics.recordRefUpdated();
                return true;
            } catch (IOException e) {
                throw new RuntimeException("Failed CAS update of ref: " + normalized, e);
            }
        }
    }

    /** Pairs a RandomAccessFile with its channel so try-with-resources closes both. */
    private static final class RandomAccessFileHolder implements AutoCloseable {
        final java.io.RandomAccessFile file;
        final FileChannel channel;

        RandomAccessFileHolder(Path path) throws IOException {
            this.file = new java.io.RandomAccessFile(path.toFile(), "rw");
            this.channel = file.getChannel();
        }

        @Override
        public void close() throws IOException {
            try {
                channel.close();
            } finally {
                file.close();
            }
        }
    }

    /**
     * Retrieves a reference by name.
     *
     * @param name the reference name (e.g., "heads/main", "refs/heads/main", or "HEAD")
     * @return the Ref object, or null if not found
     */
    public Ref getRef(String name) {
        return lockManager.withReadLock(() -> getRefLocked(name));
    }

    private Ref getRefLocked(String name) {
        String normalizedName = normalizeRefName(name);
        Path refPath = PathUtils.getRefPath(gitRoot, normalizedName);

        if (!Files.exists(refPath)) {
            return null;
        }

        try {
            // A concurrent CAS writer briefly truncates the ref file while holding the lock.
            // Rather than failing the read, retry briefly — the window is microseconds wide.
            IOException last = null;
            for (int attempt = 0; attempt < 5; attempt++) {
                try {
                    String content = Files.readString(refPath, java.nio.charset.StandardCharsets.UTF_8);
                    return Ref.parse(normalizedName, content.trim());
                } catch (IOException e) {
                    last = e;
                    Thread.sleep(2);
                }
            }
            throw last;
        } catch (IOException e) {
            throw new RuntimeException("Failed to read ref: " + name, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while reading ref: " + name, e);
        }
    }

    /**
     * Normalizes a reference name by removing "refs/" prefix if present.
     */
    private String normalizeRefName(String name) {
        if (name == null) {
            return null;
        }
        if (name.startsWith("refs/")) {
            return name.substring("refs/".length());
        }
        return name;
    }

    /**
     * Deletes a reference.
     *
     * @return true if the reference was deleted, false if it didn't exist
     */
    public boolean deleteRef(String name) {
        try (RepositoryLockManager.LockHandle ignored = lockManager.acquireReadLock()) {
            return deleteRefLocked(name);
        }
    }

    private boolean deleteRefLocked(String name) {
        if (name.equals("HEAD")) {
            throw new IllegalArgumentException("Cannot delete HEAD reference");
        }

        String normalizedName = normalizeRefName(name);
        Path refPath = PathUtils.getRefPath(gitRoot, normalizedName);

        try {
            return Files.deleteIfExists(refPath);
        } catch (IOException e) {
            throw new RuntimeException("Failed to delete ref: " + normalizedName, e);
        }
    }

    /**
     * Lists all references in the repository.
     *
     * @return list of all references
     */
    public List<Ref> listRefs() {
        return lockManager.withReadLock(this::listRefsLocked);
    }

    private List<Ref> listRefsLocked() {
        List<Ref> refs = new ArrayList<>();

        Ref headRef = getRef("HEAD");
        if (headRef != null) {
            refs.add(headRef);
        }

        if (Files.exists(refsDir)) {
            try {
                Files.walk(refsDir)
                        .filter(Files::isRegularFile)
                        .forEach(refPath -> {
                            String relativePath = refsDir.relativize(refPath).toString();
                            String refName = relativePath.replace('\\', '/');
                            Ref ref = getRef(refName);
                            if (ref != null) {
                                refs.add(ref);
                            }
                        });
            } catch (IOException e) {
                throw new RuntimeException("Failed to list refs", e);
            }
        }

        return refs;
    }

    /**
     * Gets the current HEAD reference.
     */
    public Ref getHead() {
        return getRef("HEAD");
    }

    /**
     * Sets the HEAD reference.
     */
    public void setHead(String target, boolean symbolic) {
        Ref headRef = new Ref("HEAD", target, symbolic);
        storeRef(headRef);
    }

    /**
     * Sets HEAD to point directly to a commit hash.
     */
    public void setHead(String commitHash) {
        setHead(commitHash, false);
    }

    /**
     * Resolves a reference chain to get the final commit hash.
     */
    public String resolveRef(String refName) {
        Ref ref = getRef(refName);
        if (ref == null) {
            return null;
        }
        return resolveRef(ref, new HashSet<>());
    }

    /**
     * Resolves a reference chain to get the final commit hash.
     */
    public String resolveRef(Ref ref) {
        return resolveRef(ref, new HashSet<>());
    }

    private String resolveRef(Ref ref, Set<String> visited) {
        if (ref.isDirect()) {
            return ref.getTarget();
        }

        if (!visited.add(ref.getName())) {
            return null; // Circular reference detected
        }

        Ref targetRef = getRef(ref.getTarget());
        if (targetRef == null) {
            return null; // Broken symbolic reference
        }

        return resolveRef(targetRef, visited);
    }

    /**
     * Gets the current commit hash pointed to by HEAD.
     */
    public String getCurrentCommit() {
        return resolveRef("HEAD");
    }

    /**
     * Initializes the reference directory structure.
     */
    public void initialize() {
        PathUtils.ensureDirectoryExists(refsDir);

        PathUtils.ensureDirectoryExists(refsDir.resolve("heads"));
        Ref defaultHead = Ref.symbolic("HEAD", "refs/heads/main");
        storeRef(defaultHead);
    }

    /**
     * Validates reference integrity.
     */
    public int validateIntegrity() {
        List<Ref> refs = listRefs();
        int brokenCount = 0;

        for (Ref ref : refs) {
            if (ref.isSymbolic()) {
                String resolved = resolveRef(ref);
                if (resolved == null) {
                    if (!ref.getName().equals("HEAD")) {
                        brokenCount++;
                    }
                }
            }
        }

        return brokenCount;
    }
}
