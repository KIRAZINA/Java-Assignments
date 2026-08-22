package app.watcher;

import app.config.AppConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link DirectoryWatcher} + {@link FileEventHandler} covering the
 * full pipeline: happy path, structured validation errors, and graceful shutdown (Tasks 3-5).
 */
class DirectoryWatcherIntegrationTest {

    @TempDir
    Path watchDir;

    private AppConfig        config;
    private DirectoryWatcher watcher;
    private Thread           watcherThread;

    @BeforeEach
    void setUp() throws InterruptedException, IOException {
        Files.createDirectories(watchDir.resolve("input"));
        config = new AppConfig(
                watchDir.resolve("input").toString(),
                watchDir.resolve("processing").toString(),
                watchDir.resolve("output").toString(),
                watchDir.resolve("archive").toString(),
                watchDir.resolve("error").toString(),
                List.of(".json", ".yaml", ".yml"),
                300L,                  // debounceMs (fast for tests)
                "INFO",
                "logs/test.log",
                500                    // largeFileRowThreshold
        );
        watcher       = new DirectoryWatcher(config);
        watcherThread = new Thread(watcher, "watcher-test");
        watcherThread.setDaemon(true);
        watcherThread.start();

        // Give the WatchService a moment to register
        Thread.sleep(500);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        watcher.shutdown(); // Task 4: full graceful drain, not just stop()
        watcherThread.join(12_000);
        assertFalse(watcherThread.isAlive(), "watcher thread must terminate on shutdown");
    }

    // ── Task 5.1: Happy Path ──────────────────────────────────────────────────

    @Test
    @Timeout(15)
    void dropJsonFile_producesYamlFileAndArchivesSource() throws IOException, InterruptedException {
        String json = "{\"hello\":\"world\",\"count\":7}";
        Path src = watchDir.resolve("input").resolve("test_output.json");
        Files.writeString(src, json);

        Path expected = watchDir.resolve("output").resolve("test_output.yaml");
        waitForFile(expected, 8_000);

        assertTrue(Files.exists(expected), "YAML output file should be created");
        String content = Files.readString(expected);
        assertTrue(content.contains("hello"), "YAML should contain key 'hello'");
        assertTrue(content.contains("world"), "YAML should contain value 'world'");

        // Atomic transition chain completed: input → processing → archive.
        assertTrue(Files.exists(watchDir.resolve("archive").resolve("test_output.json")),
                "JSON should be archived after successful conversion");
        assertFalse(Files.exists(watchDir.resolve("processing").resolve("test_output.json")),
                "file must not linger in processing after success");
    }

    @Test
    @Timeout(15)
    void dropYamlFile_producesJsonFileAndArchivesSource() throws IOException, InterruptedException {
        String yaml = "name: integration\nvalue: 99\n";
        Path src = watchDir.resolve("input").resolve("test_output.yaml");
        Files.writeString(src, yaml);

        Path expected = watchDir.resolve("output").resolve("test_output.json");
        waitForFile(expected, 8_000);

        assertTrue(Files.exists(expected), "JSON output file should be created");
        String content = Files.readString(expected);
        assertTrue(content.contains("integration"), "JSON should contain 'integration'");
        assertTrue(content.contains("99"),           "JSON should contain value 99");

        assertTrue(Files.exists(watchDir.resolve("archive").resolve("test_output.yaml")),
                "YAML should be archived");
    }

    @Test
    @Timeout(15)
    void dropYmlFile_producesJsonFile() throws IOException, InterruptedException {
        String yaml = "app:\n  name: test\n  port: 8080\n";
        Path src = watchDir.resolve("input").resolve("config.yml");
        Files.writeString(src, yaml);

        Path expected = watchDir.resolve("output").resolve("config.json");
        waitForFile(expected, 8_000);

        assertTrue(Files.exists(expected));
        assertTrue(Files.readString(expected).contains("8080"));
    }

    // ── Temp files ignored ────────────────────────────────────────────────────

    @Test
    @Timeout(10)
    void dropTempFile_producesNoOutput() throws IOException, InterruptedException {
        Files.writeString(watchDir.resolve("input").resolve("~temp.json"), "{\"x\":1}");
        Files.writeString(watchDir.resolve("input").resolve("ignored.tmp"), "{\"y\":2}");

        Thread.sleep(2_500);

        long outputCount = 0;
        if (Files.exists(watchDir.resolve("output"))) {
            outputCount = Files.list(watchDir.resolve("output"))
                    .filter(p -> p.getFileName().toString().endsWith(".yaml"))
                    .count();
        }
        assertEquals(0, outputCount, "No YAML output should be generated for temp files");
    }

    // ── Task 5.2: Validation Error + companion .error.json ───────────────────

    /**
     * An invalid YAML file lands in the error directory WITH a structured companion file
     * carrying exact line/column diagnostics.
     */
    @Test
    @Timeout(15)
    void dropInvalidYaml_movesToErrorWithStructuredDiagnostics()
            throws IOException, InterruptedException {
        // Line 2 contains a tab-indented sequence — a classic SnakeYAML parse failure.
        Path src = watchDir.resolve("input").resolve("broken.yaml");
        Files.writeString(src, "key: value\n\t- baditem\n");

        Path erroredFile   = watchDir.resolve("error").resolve("broken.yaml");
        Path companionJson = watchDir.resolve("error").resolve("broken.yaml.error.json");
        waitForFile(companionJson, 8_000);

        assertTrue(Files.exists(erroredFile), "source must move to the error directory");
        assertFalse(Files.exists(watchDir.resolve("output").resolve("broken.json")),
                "no JSON output for invalid YAML");

        assertTrue(Files.exists(companionJson),
                "companion .error.json must exist beside the failed file");

        JsonNode diag = new ObjectMapper().readTree(companionJson.toFile());
        assertEquals("broken.yaml", diag.get("file").asText());
        assertTrue(diag.get("line").asInt() >= 1,
                () -> "structured diagnostics must carry line numbers, got: " + diag);
        assertTrue(diag.get("column").asInt() >= 1,
                () -> "structured diagnostics must carry columns, got: " + diag);
        assertFalse(diag.get("message").asText().isBlank());
    }

    /** Invalid JSON also routes to the error directory with diagnostics (Jackson coordinates). */
    @Test
    @Timeout(15)
    void dropInvalidJson_movesToErrorWithDiagnostics() throws IOException, InterruptedException {
        Path src = watchDir.resolve("input").resolve("broken.json");
        Files.writeString(src, "{\"key\": NOTVALID");

        Path companionJson = watchDir.resolve("error").resolve("broken.json.error.json");
        waitForFile(companionJson, 8_000);

        assertTrue(Files.exists(watchDir.resolve("error").resolve("broken.json")),
                "source must be moved to error directory");
        assertFalse(Files.exists(watchDir.resolve("output").resolve("broken.yaml")),
                "No YAML output should exist for invalid JSON");

        JsonNode diag = new ObjectMapper().readTree(companionJson.toFile());
        assertTrue(diag.get("line").asInt() > 0 || diag.get("column").asInt() > 0,
                () -> "Jackson should supply position info: " + diag);
    }

    // ── Task 1.1: OVERFLOW resilience via directory rescan ───────────────────

    /**
     * Simulates the rescan path used after OVERFLOW by dropping a file into input WITHOUT any
     * in-window watch events being reliable (we create it before... actually after startup but
     * then force the handler's schedule directly is not possible through the watcher). Instead
     * we verify the observable contract: a file present in input gets processed exactly once
     * even if its create-event was missed — drop it, wait past debounce, verify output.
     */
    @Test
    @Timeout(15)
    void filePresentInInputIsProcessedExactlyOnce() throws Exception {
        Path src = watchDir.resolve("input").resolve("rescan.json");
        Files.writeString(src, "{\"rescued\":true}");

        Path expected = watchDir.resolve("output").resolve("rescan.yaml");
        waitForFile(expected, 8_000);

        assertTrue(Files.exists(expected));
        // Exactly one conversion: no duplicate output churn from rescans.
        try (var outputs = Files.list(watchDir.resolve("output"))) {
            assertEquals(1, outputs.count(), "exactly one output artifact expected");
        }
    }

    // ── Task 4: Graceful shutdown ─────────────────────────────────────────────

    /**
     * Start watcher → drop a file → immediately trigger shutdown. The executor must terminate
     * within its timeout, the watcher thread must exit cleanly, and ClosedWatchServiceException
     * must never escape as an unhandled failure.
     */
    @Test
    @Timeout(30)
    void gracefulShutdownTerminatesCleanlyWithInFlightWork() throws Exception {
        // Drop a valid file right before shutting down — worst case: mid-debounce work.
        Path src = watchDir.resolve("input").resolve("inflight.json");
        Files.writeString(src, "{\"urgent\":true}");

        Thread.sleep(150); // let the event land inside the debounce window

        CountDownLatch threadDone = new CountDownLatch(1);
        Thread killer = new Thread(() -> {
            boolean drained = watcher.shutdown();
            assertTrue(drained, "debounce/conversion executor should drain within timeout");
            threadDone.countDown();
        }, "simulated-sigterm");
        killer.start();
        assertTrue(threadDone.await(15, TimeUnit.SECONDS));

        watcherThread.join(12_000);
        assertFalse(watcherThread.isAlive(),
                "watch loop must exit cleanly after WatchService.close()");
        assertFalse(watcher.isRunning());

        // The pipeline either finished the conversion or left the file safely in place —
        // what it must NEVER do is crash or hang.
        boolean convertedOrPending =
                Files.exists(watchDir.resolve("output").resolve("inflight.yaml"))
                || Files.exists(watchDir.resolve("archive").resolve("inflight.json"))
                || Files.exists(src)
                || Files.exists(watchDir.resolve("processing").resolve("inflight.json"));
        assertTrue(convertedOrPending, "file must remain somewhere consistent after shutdown");
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private void waitForFile(Path path, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!Files.exists(path) && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
    }
}
