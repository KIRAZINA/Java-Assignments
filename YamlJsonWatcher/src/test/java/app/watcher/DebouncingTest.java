package app.watcher;

import app.config.AppConfig;
import app.converter.ConversionResult;
import app.converter.FileConverter;
import app.logging.ConversionLogger;
import app.validator.FileValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 5.3: rapidly create/modify a file 10 times inside the debounce window and assert the
 * conversion pipeline runs exactly ONCE once the file goes idle.
 */
class DebouncingTest {

    @TempDir
    Path watchDir;

    private FileEventHandler handler;
    private AtomicInteger conversions;

    @BeforeEach
    void setUp() {
        conversions = new AtomicInteger();

        AppConfig config = new AppConfig(
                watchDir.resolve("input").toString(),
                watchDir.resolve("processing").toString(),
                watchDir.resolve("output").toString(),
                "",                       // archiveDir unused here
                watchDir.resolve("error").toString(),
                List.of(".json", ".yaml", ".yml"),
                400L,                     // debounceMs — long enough to absorb a rapid burst
                "INFO",
                "logs/test.log",
                500);

        // Counting converter: every actual pipeline run bumps the counter exactly once.
        FileConverter counting = new FileConverter() {
            @Override
            public ConversionResult convertJsonToYaml(Path src, Path dest) {
                conversions.incrementAndGet();
                return super.convertJsonToYaml(src, dest);
            }
        };

        handler = new FileEventHandler(config, new FileValidator(), counting,
                new ConversionLogger(config.largeFileRowThreshold()));
    }

    @AfterEach
    void tearDown() {
        handler.shutdown(5);
    }

    @Test
    void tenRapidEventsProduceExactlyOneConversion() throws Exception {
        Path inputDir = Files.createDirectories(watchDir.resolve("input"));
        Path file = inputDir.resolve("burst.json");

        // Simulate a slow writer: create + 9 modifications, all within ~200 ms (< debounce 400).
        int eventsSent = 0;
        for (int i = 0; i < 10; i++) {
            if (i == 0) {
                Files.writeString(file, "{\"i\":" + i + "}");
            } else {
                // Re-writing (not appending) mirrors how writers actually flush chunks.
                Files.writeString(file, "{\"i\":" + i + ",\"pad\":\"" + "x".repeat(i * 10) + "\"}");
            }
            handler.schedule(file);   // each event restarts this path's idle timer
            eventsSent++;
            Thread.sleep(20);
        }

        assertEquals(10, eventsSent);
        assertTrue(handler.pendingCount() <= 1,
                "at most one pending task may exist per path");

        // Nothing may run while events keep arriving inside the window...
        MILLISECONDS.sleep(100);
        assertEquals(0, conversions.get(), "conversion fired before the file went idle");

        // ...and exactly ONE run happens after the last event's timer expires.
        waitFor(3_000, () -> conversions.get() >= 1);

        // Give any stray second run a fair chance to appear, then assert there was none.
        Thread.sleep(600);
        assertEquals(1, conversions.get(),
                "pipeline must have run exactly once for the whole burst");
    }

    /** Two distinct files debounced independently: one event each → two conversions. */
    @Test
    void differentFilesDebounceIndependently() throws Exception {
        Path inputDir = Files.createDirectories(watchDir.resolve("input"));
        Path a = inputDir.resolve("a.json");
        Path b = inputDir.resolve("b.json");
        Files.writeString(a, "{\"a\":1}");
        Files.writeString(b, "{\"b\":2}");

        handler.schedule(a);
        handler.schedule(b);

        waitFor(3_000, () -> conversions.get() == 2);
        assertEquals(2, conversions.get());
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private interface Condition {
        boolean check();
    }

    /** Polls until {@code condition} holds or {@code timeoutMs} elapses. */
    private static void waitFor(long timeoutMs, Condition condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.check() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
    }
}
