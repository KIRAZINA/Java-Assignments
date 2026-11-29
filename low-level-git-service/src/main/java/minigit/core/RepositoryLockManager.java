package minigit.core;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * Repository-wide shared/exclusive barrier used to coordinate object/ref writers with
 * reachability garbage collection.
 *
 * <p>The lock is <strong>fair</strong>: a writer (GC) queues at the head of the wait list, so
 * new readers cannot continuously jump ahead and starve it. Every acquisition is additionally
 * bounded by {@link #DEFAULT_TIMEOUT}, preventing a lost or long-running transaction from
 * hanging callers indefinitely. The same manager instance must be shared by the object store,
 * ref manager, transaction manager, and GC entry points; {@link Repository} wires them together.
 *</p>
 *
 * <p>Readers are reentrant, matching a transaction that holds the read lock for its whole
 * lifetime and then performs nested object/ref operations. A thread holding the write lock may
 * acquire a read lock (needed because GC walks the object graph using the same store APIs).</p>
 */
public final class RepositoryLockManager {

    /** Default maximum time a caller waits for a repository lock. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private final long timeoutNanos;

    /** Creates a manager with the default bounded wait. */
    public RepositoryLockManager() {
        this(DEFAULT_TIMEOUT);
    }

    /**
     * Creates a manager with an explicit bounded wait.
     *
     * @param timeout positive maximum time to wait for a lock
     */
    public RepositoryLockManager(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Repository lock timeout must be positive");
        }
        try {
            this.timeoutNanos = timeout.toNanos();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Repository lock timeout is too large", e);
        }
    }

    /** @return the configured bounded wait. */
    public Duration getTimeout() {
        return Duration.ofNanos(timeoutNanos);
    }

    /**
     * Acquires shared access for an object write, ref update, or transaction.
     *
     * @throws RepositoryLockTimeoutException if GC holds the exclusive lock too long
     */
    public LockHandle acquireReadLock() {
        return acquire(false);
    }

    /**
     * Acquires exclusive access for a GC sweep.
     *
     * @throws RepositoryLockTimeoutException if active transactions do not drain in time
     */
    public LockHandle acquireWriteLock() {
        return acquire(true);
    }

    private LockHandle acquire(boolean write) {
        Lock target = write ? lock.writeLock() : lock.readLock();
        String kind = write ? "write" : "read";
        boolean acquired;
        try {
            acquired = target.tryLock(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RepositoryLockTimeoutException(
                    "Interrupted while waiting for repository " + kind + " lock", e);
        }
        if (!acquired) {
            throw new RepositoryLockTimeoutException(
                    "Timed out after " + getTimeout() + " waiting for repository " + kind + " lock");
        }
        return new LockHandle(target);
    }

    /** Runs an action while holding shared access; the lock is always released. */
    public void withReadLock(Runnable action) {
        Objects.requireNonNull(action, "action");
        try (LockHandle ignored = acquireReadLock()) {
            action.run();
        }
    }

    /** Runs an action while holding shared access and returns its result. */
    public <T> T withReadLock(Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        try (LockHandle ignored = acquireReadLock()) {
            return action.get();
        }
    }

    /** Runs an action while holding exclusive access; the lock is always released. */
    public void withWriteLock(Runnable action) {
        Objects.requireNonNull(action, "action");
        try (LockHandle ignored = acquireWriteLock()) {
            action.run();
        }
    }

    /** Runs an action while holding exclusive access and returns its result. */
    public <T> T withWriteLock(Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        try (LockHandle ignored = acquireWriteLock()) {
            return action.get();
        }
    }

    /** @return true; the lock is configured for fair writer scheduling. */
    public boolean isFair() {
        return lock.isFair();
    }

    /** @return number of currently held read locks (including reentrant holds). */
    public int getReadLockCount() {
        return lock.getReadLockCount();
    }

    /** @return true while a thread holds the exclusive GC lock. */
    public boolean isWriteLocked() {
        return lock.isWriteLocked();
    }

    /** @return true when a reader or writer is queued. */
    public boolean hasQueuedThreads() {
        return lock.hasQueuedThreads();
    }

    /** @return true when the current thread holds the exclusive GC lock. */
    public boolean isWriteLockedByCurrentThread() {
        return lock.isWriteLockedByCurrentThread();
    }

    /** @return number of threads currently queued for either lock mode. */
    public int getQueueLength() {
        return lock.getQueueLength();
    }

    /**
     * A held lock that must be closed on the same thread that acquired it.
     * Implements {@link AutoCloseable} so callers can use try-with-resources and release the
     * lock even when the protected operation throws.
     */
    public static final class LockHandle implements AutoCloseable {
        private final Lock lock;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private LockHandle(Lock lock) {
            this.lock = lock;
        }

        /** Releases this acquisition exactly once. */
        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                lock.unlock();
            }
        }

        /** @return true until {@link #close()} has released the lock. */
        public boolean isHeld() {
            return !released.get();
        }
    }
}
