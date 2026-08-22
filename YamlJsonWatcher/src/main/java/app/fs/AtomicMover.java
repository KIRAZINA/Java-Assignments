package app.fs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Atomic file-move helper with transient-failure retry (Task 1.2).
 *
 * <h2>Why ATOMIC_MOVE?</h2>
 * <p>A plain {@code Files.move} on some platforms degrades to copy+delete, which a concurrent
 * watcher can observe as a partially-written destination. {@link StandardCopyOption#ATOMIC_MOVE}
 * instructs the OS to perform the rename in one indivisible step — any observer sees either the
 * file fully at the source or fully at the destination, never in between.</p>
 *
 * <h2>Why retry? (The Windows antivirus dance)</h2>
 * <p>On Windows, newly created files are frequently held with an exclusive lock for a few
 * milliseconds by antivirus/indexing services (Defender scans every drop). The move then fails
 * with {@link AccessDeniedException} even though nothing is "wrong". The industry-standard
 * workaround is a short bounded retry with backoff — by the second or third attempt the scanner
 * has released its handle. We retry up to 3 times with 100 ms backoff before giving up.</p>
 *
 * <p>If the filesystem does not support atomic renames at all
 * ({@link AtomicMoveNotSupportedException}, e.g. moving across devices), we fall back to a
 * plain replace-existing move and say so loudly in the logs.</p>
 */
public final class AtomicMover {

    private static final Logger log = LoggerFactory.getLogger(AtomicMover.class);

    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_BACKOFF_MS = 100;

    private AtomicMover() {
    }

    /**
     * Moves {@code src} to {@code dst} atomically, retrying transient lock failures.
     *
     * @throws IOException after all retries are exhausted, or on non-transient errors
     */
    public static void move(Path src, Path dst) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                Files.move(src, dst,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AtomicMoveNotSupportedException e) {
                // Filesystem cannot rename atomically (e.g. cross-device): degrade gracefully.
                log.warn("Atomic move unsupported for {} → {}; falling back to plain move", src, dst);
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException e) {
                // Transient OS lock (antivirus/indexer still holding the fresh file) — retry.
                last = e;
                log.debug("Move attempt {}/{} denied (file locked?): {} — retrying in {} ms",
                        attempt, MAX_ATTEMPTS, src.getFileName(), RETRY_BACKOFF_MS);
                if (attempt < MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(RETRY_BACKOFF_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while waiting to retry move", ie);
                    }
                }
            }
        }
        throw last != null ? last : new IOException("Move failed after " + MAX_ATTEMPTS + " attempts");
    }
}
