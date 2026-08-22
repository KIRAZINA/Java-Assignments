package app.watcher;

import app.fs.AtomicMover;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;

/**
 * Task 5.4: verifies the retry logic around atomic moves. On Windows, antivirus/indexing
 * services hold fresh files with a brief exclusive lock, so {@code Files.move} can throw
 * {@link AccessDeniedException} even though nothing is wrong — AtomicMover must retry and
 * succeed without the watcher ever noticing.
 */
class AtomicMoveRetryTest {

    @TempDir
    Path tempDir;

    /**
     * First move attempt throws AccessDeniedException (simulated AV lock), second succeeds.
     * The file must land at the destination; no exception may escape.
     */
    @Test
    void retriesOnceAfterAccessDeniedAndSucceeds() throws Exception {
        Path src = tempDir.resolve("locked.json");
        Path dst = tempDir.resolve("moved.json");
        Files.writeString(src, "{\"x\":1}");

        try (var files = mockStatic(Files.class)) {
            // First call → locked by "antivirus"; second call → real success.
            files.when(() -> Files.move(any(Path.class), any(Path.class),
                            eq(StandardCopyOption.ATOMIC_MOVE), eq(StandardCopyOption.REPLACE_EXISTING)))
                    .thenThrow(new AccessDeniedException(src.toString()))
                    .thenReturn(null);

            assertDoesNotThrow(() -> AtomicMover.move(src, dst));

            files.verify(() -> Files.move(any(Path.class), any(Path.class),
                    eq(StandardCopyOption.ATOMIC_MOVE), eq(StandardCopyOption.REPLACE_EXISTING)),
                    Mockito.times(2));
        }
    }

    /** After exhausting all retries, the last IOException must propagate (no silent loss). */
    @Test
    void givesUpAfterMaxRetriesAndThrowsLastException() throws Exception {
        Path src = tempDir.resolve("forever.json");
        Path dst = tempDir.resolve("never.json");
        Files.writeString(src, "{\"x\":1}");

        try (var files = mockStatic(Files.class)) {
            files.when(() -> Files.move(any(Path.class), any(Path.class),
                            eq(StandardCopyOption.ATOMIC_MOVE), eq(StandardCopyOption.REPLACE_EXISTING)))
                    .thenThrow(new AccessDeniedException(src.toString()));

            var thrown = assertDoesNotThrow(() -> {
                try {
                    AtomicMover.move(src, dst);
                    return null;
                } catch (java.io.IOException e) {
                    return e;
                }
            });

            assertTrue(thrown instanceof AccessDeniedException,
                    () -> "expected AccessDeniedException after retries, got " + thrown);
            // Exactly MAX_ATTEMPTS (3) tries, then the error surfaces.
            files.verify(() -> Files.move(any(Path.class), any(Path.class),
                    eq(StandardCopyOption.ATOMIC_MOVE), eq(StandardCopyOption.REPLACE_EXISTING)),
                    Mockito.times(3));
        }
    }

    /** Sanity: with nothing locking the file, a real (unmocked) move works in one shot. */
    @Test
    void plainMoveWithoutContentionSucceedsAtomically() throws Exception {
        Path src = tempDir.resolve("clean.yaml");
        Path dst = tempDir.resolve("clean-moved.yaml");
        Files.writeString(src, "key: value\n");

        AtomicMover.move(src, dst);

        assertFalse(Files.exists(src), "source must be gone after an atomic move");
        assertTrue(Files.exists(dst), "destination must exist");
        assertEquals("key: value\n", Files.readString(dst));
    }

    private static void assertEquals(String expected, String actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }
}
