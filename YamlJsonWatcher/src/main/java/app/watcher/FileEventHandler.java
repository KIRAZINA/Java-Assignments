package app.watcher;

import app.config.AppConfig;
import app.converter.ConversionResult;
import app.converter.FileConverter;
import app.fs.AtomicMover;
import app.logging.ConversionLogger;
import app.validator.FileValidator;
import app.validator.ValidationError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Handles file-change events with <strong>per-file resettable debouncing</strong> (Task 2),
 * then runs the validate → convert → archive/error pipeline using atomic moves.
 *
 * <h2>Why debouncing must be resettable</h2>
 * <p>A naive {@code Thread.sleep(500)} after the first event processes whatever exists when the
 * sleep ends — but a slow network copy or FTP upload emits ENTRY_MODIFY events every few hundred
 * milliseconds while the file is still growing. Processing mid-copy yields truncated or empty
 * input. The correct model is an <em>idle timer</em>: every event for a path CANCELS the
 * previous timer and schedules a fresh one. Only when the filesystem has been quiet for
 * {@code debounceMs} does the task fire — which means the writer has finished and closed the
 * file.</p>
 *
 * <p>Mechanically: a {@link ScheduledExecutorService} plus a
 * {@code ConcurrentHashMap<String, ScheduledFuture<?>>} keyed by absolute path. On each event:
 * cancel-and-replace. The map entry is removed once the task actually runs, so memory stays
 * bounded by the number of currently-active files rather than growing forever.</p>
 */
public class FileEventHandler {

    private static final Logger log = LoggerFactory.getLogger(FileEventHandler.class);

    private final AppConfig       config;
    private final FileValidator   validator;
    private final FileConverter   converter;
    private final ConversionLogger conversionLogger;

    /** Per-path idle timers (Task 2): absolute path → scheduled processing task. */
    private final ConcurrentHashMap<String, ScheduledFuture<?>> pendingTasks = new ConcurrentHashMap<>();

    /** Runs debounced processing tasks; daemon threads so they never block JVM exit. */
    private final ScheduledExecutorService debounceExecutor =
            Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "debounce-worker");
                t.setDaemon(true);
                return t;
            });

    /** Volatile shutdown flag: once set, no new conversions are started (Task 4). */
    private volatile boolean shuttingDown = false;

    public FileEventHandler(AppConfig config) {
        this(config, new FileValidator(), new FileConverter(),
                new ConversionLogger(config.largeFileRowThreshold()));
    }

    /** Constructor for testing with injected dependencies. */
    FileEventHandler(AppConfig config,
                     FileValidator validator,
                     FileConverter converter,
                     ConversionLogger conversionLogger) {
        this.config           = config;
        this.validator        = validator;
        this.converter        = converter;
        this.conversionLogger = conversionLogger;
    }

    // ── Debouncing API ─────────────────────────────────────────────────────────

    /**
     * Schedules (or re-schedules) processing of {@code path} after the debounce window.
     * Called on EVERY watch event for the file; only when the events stop arriving does the
     * pipeline actually run.
     */
    public void schedule(Path path) {
        String key = path.toAbsolutePath().toString();
        long delay = Math.max(1, config.debounceMs());

        // Cancel any pending timer for this path — it has been touched again, restart the clock.
        ScheduledFuture<?> previous = pendingTasks.get(key);
        if (previous != null) {
            previous.cancel(false);
            log.debug("Debounce timer restarted for {} (new event while idle timer was running)",
                    path.getFileName());
        }

        ScheduledFuture<?> future = debounceExecutor.schedule(
                () -> {
                    pendingTasks.remove(key);
                    handle(path);
                },
                delay, TimeUnit.MILLISECONDS);
        pendingTasks.put(key, future);
    }

    /**
     * Graceful shutdown (Task 4): stop accepting work, then drain the pool. In-flight
     * conversions finish; merely-scheduled ones are cancelled.
     *
     * @return true if all workers terminated within the timeout
     */
    public boolean shutdown(long timeoutSeconds) {
        shuttingDown = true;
        debounceExecutor.shutdown();
        try {
            boolean terminated = debounceExecutor.awaitTermination(timeoutSeconds, TimeUnit.SECONDS);
            if (!terminated) {
                log.warn("Debounce executor did not terminate in {}s — cancelling remaining tasks",
                        timeoutSeconds);
                debounceExecutor.shutdownNow();
            }
            return terminated;
        } catch (InterruptedException e) {
            debounceExecutor.shutdownNow();
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public boolean isShuttingDown() {
        return shuttingDown;
    }

    /** Number of files currently inside the debounce window (exposed for tests). */
    int pendingCount() {
        return pendingTasks.size();
    }

    // ── Processing pipeline ────────────────────────────────────────────────────

    /**
     * Processes the given path as a potential conversion candidate.
     */
    void handle(Path path) {
        try {
            if (shuttingDown) {
                log.info("Shutdown in progress — skipping new conversion for {}", path.getFileName());
                return;
            }
            if (!shouldProcess(path)) {
                return;
            }

            Path processingDir = Paths.get(config.processingDir());
            Files.createDirectories(processingDir);
            Path processingPath = processingDir.resolve(path.getFileName());

            try {
                // Task 1.2: atomic transition into processing so no observer ever sees a
                // half-moved file, with retries against transient Windows locks.
                AtomicMover.move(path, processingPath);
            } catch (IOException e) {
                log.error("Failed to move file to processing directory: {}", e.getMessage());
                return;
            }

            String fileName = processingPath.getFileName().toString().toLowerCase();
            boolean isJson  = fileName.endsWith(".json");
            boolean isYaml  = fileName.endsWith(".yaml") || fileName.endsWith(".yml");

            if (isJson) {
                handleJson(processingPath);
            } else if (isYaml) {
                handleYaml(processingPath);
            }
        } catch (Exception e) {
            log.error("Unexpected error while handling file {}: {}", path, e.getMessage(), e);
        }
    }

    // ── Internal logic ─────────────────────────────────────────────────────────

    private void handleJson(Path src) {
        Optional<ValidationError> error = validator.validateJson(src);
        if (error.isPresent()) {
            failWith(src, "Validation failed", error.get(), 0);
            return;
        }
        convertAndRoute(src, buildDestPath(src, ".yaml"), true);
    }

    private void handleYaml(Path src) {
        Optional<ValidationError> error = validator.validateYaml(src);
        if (error.isPresent()) {
            failWith(src, "Validation failed", error.get(), 0);
            return;
        }
        convertAndRoute(src, buildDestPath(src, ".json"), false);
    }

    private void convertAndRoute(Path src, Path dest, boolean jsonToYaml) {
        ConversionResult result = jsonToYaml
                ? converter.convertJsonToYaml(src, dest)
                : converter.convertYamlToJson(src, dest);

        if (result.status() == app.converter.ConversionStatus.SUCCESS) {
            conversionLogger.log(result);
            moveToArchive(src);
        } else {
            conversionLogger.logFailure(result);
            moveToError(src, ValidationError.withoutPosition(
                    name(src), result.diagnostics()));
        }
    }

    private void failWith(Path src, String prefix, ValidationError error, int rowCount) {
        ConversionResult failure = ConversionResult.failure(src, sizeOf(src), 0L,
                prefix + ": " + error.message() + " (line " + error.line()
                        + ", col " + error.column() + ")");
        conversionLogger.logFailure(failure);
        moveToError(src, error);
    }

    /**
     * Returns true only if the file should be processed.
     * Skips directories, temp files, and files with non-target extensions.
     */
    private boolean shouldProcess(Path path) {
        if (Files.isDirectory(path)) {
            return false;
        }

        String name = path.getFileName().toString();

        if (name.startsWith("~") || name.startsWith(".") || name.endsWith(".tmp")) {
            log.debug("Skipping temp/hidden file: {}", name);
            return false;
        }

        String lower = name.toLowerCase();
        List<String> extensions = config.extensions();
        boolean matched = extensions.stream().anyMatch(lower::endsWith);
        if (!matched) {
            log.debug("Skipping file with unsupported extension: {}", name);
        }
        return matched;
    }

    /**
     * Builds the destination path, replacing the source extension with {@code newExt}
     * and routing the output to the configured output directory.
     */
    private Path buildDestPath(Path src, String newExt) {
        String srcName  = src.getFileName().toString();
        String baseName = srcName.contains(".")
                ? srcName.substring(0, srcName.lastIndexOf('.'))
                : srcName;
        Path outputDir  = Paths.get(config.outputDir());
        return outputDir.resolve(baseName + newExt);
    }

    private void moveToArchive(Path src) {
        String archiveDirStr = config.archiveDir();
        if (archiveDirStr == null || archiveDirStr.isBlank()) {
            try { Files.deleteIfExists(src); } catch (IOException ignored) {}
            return;
        }
        try {
            Path archiveDir = Paths.get(archiveDirStr);
            Files.createDirectories(archiveDir);
            AtomicMover.move(src, archiveDir.resolve(src.getFileName()));
        } catch (IOException e) {
            log.error("Failed to move {} to archive: {}", src.getFileName(), e.getMessage());
        }
    }

    /**
     * Moves a failed file to the error directory and writes a structured companion
     * {@code .error.json} beside it containing line/column diagnostics (Task 3.2).
     */
    private void moveToError(Path src, ValidationError error) {
        String errorDirStr = config.errorDir();
        if (errorDirStr == null || errorDirStr.isBlank()) {
            return; // left in processing
        }
        try {
            Path errorDir = Paths.get(errorDirStr);
            Files.createDirectories(errorDir);
            Path dest = errorDir.resolve(src.getFileName());
            AtomicMover.move(src, dest);

            String companionName = src.getFileName().toString() + ".error.json";
            Files.writeString(errorDir.resolve(companionName), error.toJson());
            log.info("Moved '{}' to error directory with diagnostics {}:{}",
                    src.getFileName(), error.line(), error.column());
        } catch (IOException e) {
            log.error("Failed to move {} to error directory: {}", src.getFileName(), e.getMessage());
        }
    }

    private long sizeOf(Path path) {
        try {
            return Files.exists(path) ? Files.size(path) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static String name(Path path) {
        return path != null && path.getFileName() != null ? path.getFileName().toString() : "";
    }
}
