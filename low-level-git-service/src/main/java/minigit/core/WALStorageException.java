package minigit.core;

/**
 * Raised when a WAL durability operation (read, fsync, truncate, or atomic replace) fails.
 * Recovery treats this as fatal: continuing without a durable repair could expose partially
 * rolled-back state to the next process.
 */
public class WALStorageException extends RuntimeException {

    public WALStorageException(String message) {
        super(message);
    }

    public WALStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
