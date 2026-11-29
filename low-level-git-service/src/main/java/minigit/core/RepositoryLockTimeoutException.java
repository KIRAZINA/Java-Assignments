package minigit.core;

/**
 * Thrown when a repository read or write lock cannot be acquired within the configured
 * bounded wait. This prevents callers from blocking forever behind a long-running GC or
 * a transaction that was never closed.
 */
public class RepositoryLockTimeoutException extends IllegalStateException {

    public RepositoryLockTimeoutException(String message) {
        super(message);
    }

    public RepositoryLockTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
