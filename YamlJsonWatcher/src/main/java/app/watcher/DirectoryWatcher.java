package app.watcher;

import app.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static java.nio.file.StandardWatchEventKinds.OVERFLOW;

/**
 * Monitors the input directory with Java NIO {@link WatchService} and delegates events to
 * {@link FileEventHandler}'s debouncer. Built to survive real filesystem behaviour (Task 1):
 *
 * <h2>OVERFLOW</h2>
 * <p>The OS queues watch events in a fixed-size buffer. Under a burst (dropping 10,000 files at
 * once) it can overflow, silently discarding events; the service then reports {@code OVERFLOW}
 * on the next poll. There is no way to recover the lost events — the only correct response is to
 * treat the directory listing as ground truth and trigger a full rescan, which re-schedules any
 * file we might have missed through the (idempotent) debounce pipeline.</p>
 *
 * <h2>Directory deleted / recreated</h2>
 * <p>If the watched directory itself is removed, the OS invalidates our {@link WatchKey}; after
 * that the service delivers nothing, forever. {@code key.reset()} returns false to signal this.
 * Instead of exiting, we wait for the directory to come back (recreating it if needed) and
 * re-register — the watcher survives the round trip.</p>
 *
 * <h2>Graceful shutdown (Task 4)</h2>
 * <p>{@link #shutdown()} flips a volatile flag so no NEW work is accepted, closes the
 * {@link WatchService} (which unblocks a thread parked in {@code poll()} via
 * {@link ClosedWatchServiceException}), and drains the handler's debounce executor with
 * {@code awaitTermination(10s)} so in-flight conversions finish cleanly.</p>
 */
public class DirectoryWatcher implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(DirectoryWatcher.class);

    private final AppConfig        config;
    private final FileEventHandler handler;
    private final AtomicBoolean    running = new AtomicBoolean(false);

    /** Volatile so the shutdown hook can close it while the loop is parked in poll(). */
    private volatile WatchService watchService;
    /** Task 4: once true, new watch events are ignored. */
    private volatile boolean isShuttingDown = false;

    public DirectoryWatcher(AppConfig config) {
        this(config, new FileEventHandler(config));
    }

    /** Constructor for testing with a custom event handler. */
    public DirectoryWatcher(AppConfig config, FileEventHandler handler) {
        this.config  = config;
        this.handler = handler;
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * Graceful shutdown (Task 4). Safe to call from a JVM shutdown hook or any other thread:
     * <ol>
     *   <li>sets the shutting-down flag (no new events accepted),</li>
     *   <li>closes the WatchService (unblocks the polling thread),</li>
     *   <li>drains the debounce/conversion executor (in-flight conversions finish).</li>
     * </ol>
     *
     * @return true if all workers terminated within their timeouts
     */
    public boolean shutdown() {
        isShuttingDown = true;
        running.set(false);
        log.info("Shutdown signal received — stopping watcher...");

        if (watchService != null) {
            try {
                watchService.close(); // causes poll() to throw ClosedWatchServiceException → clean exit
            } catch (IOException e) {
                log.warn("Error closing WatchService: {}", e.getMessage());
            }
        }

        boolean drained = handler.shutdown(10);
        running.set(false);
        log.info("Graceful shutdown completed");
        return drained;
    }

    /** Signals the watcher loop to stop at the next poll timeout (lighter than shutdown()). */
    public void stop() {
        running.set(false);
        log.info("DirectoryWatcher stop requested.");
    }

    /** Returns true if the watcher is currently running. */
    public boolean isRunning() {
        return running.get();
    }

    // ── Runnable entry point ───────────────────────────────────────────────────

    @Override
    public void run() {
        Path inputDir     = Paths.get(config.inputDir()).toAbsolutePath();
        Path processingDir = Paths.get(config.processingDir()).toAbsolutePath();
        Path outputDir     = Paths.get(config.outputDir()).toAbsolutePath();
        Path archiveDir    = Paths.get(config.archiveDir()).toAbsolutePath();
        Path errorDir      = Paths.get(config.errorDir()).toAbsolutePath();

        try {
            Files.createDirectories(inputDir);
            Files.createDirectories(processingDir);
            Files.createDirectories(outputDir);
            Files.createDirectories(archiveDir);
            Files.createDirectories(errorDir);
        } catch (IOException e) {
            log.error("Cannot create necessary directories: {}", e.getMessage());
            return;
        }

        log.info("Watching directory: {}", inputDir);

        try {
            watchService = FileSystems.getDefault().newWatchService();
        } catch (IOException e) {
            log.error("Cannot create WatchService: {}", e.getMessage());
            return;
        }

        running.set(true);
        try {
            watchLoop(inputDir);
        } finally {
            running.set(false);
            log.info("DirectoryWatcher stopped.");
        }
    }

    /**
     * Outer loop handles (re-)registration; inner loop polls events for one registration
     * epoch. A broken epoch (directory deleted) simply falls back to the outer loop.
     */
    private void watchLoop(Path inputDir) {
        while (running.get() && !isShuttingDown) {
            WatchKey key = registerOrNull(inputDir);
            if (key == null) {
                sleepQuietly(1_000); // directory missing — retry shortly
                continue;
            }

            boolean epochHealthy = true;
            while (epochHealthy && running.get() && !isShuttingDown) {
                WatchKey signalled;
                try {
                    // Poll with timeout so the running/shutting-down flags are checked regularly.
                    signalled = watchService.poll(1, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (ClosedWatchServiceException e) {
                    // Task 4 poison-pill: close() from the shutdown hook lands here — a NORMAL
                    // exit path, never an error. Log and leave both loops cleanly.
                    log.info("WatchService closed — exiting watch loop.");
                    return;
                }

                if (signalled == null) {
                    continue; // quiet second — re-check flags
                }
                if (signalled != key) {
                    signalled.cancel(); // stale registration — ignore defensively
                    continue;
                }

                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == OVERFLOW) {
                        // Task 1.1: lost events are unrecoverable — rescan is the only fix.
                        log.warn("WatchService OVERFLOW — events were dropped, rescanning input directory.");
                        rescan(inputDir);
                        continue;
                    }

                    @SuppressWarnings("unchecked")
                    WatchEvent<Path> pathEvent = (WatchEvent<Path>) event;
                    Path absolute = inputDir.resolve(pathEvent.context());

                    if (event.kind() == ENTRY_DELETE) {
                        // Deleting files inside the dir is routine; nothing to schedule.
                        log.debug("File deleted before processing: {}", absolute.getFileName());
                        continue;
                    }

                    // Task 2: every CREATE/MODIFY restarts this file's idle timer.
                    handler.schedule(absolute);
                }

                if (!key.reset()) {
                    // Task 1.1: directory was deleted (and possibly recreated). Break to the
                    // outer loop, which recreates + re-registers instead of dying.
                    epochHealthy = false;
                }
            }

            if (epochHealthy && running.get() && !isShuttingDown) {
                log.warn("Watch epoch ended unexpectedly for '{}'; re-registering...", inputDir);
            } else if (!epochHealthy && running.get() && !isShuttingDown) {
                log.warn("Watch key invalidated — directory '{}' was deleted or recreated; "
                        + "waiting for it to reappear...", inputDir);
            }
        }
    }

    /** Registers the directory, creating it first if some external process removed it. */
    private WatchKey registerOrNull(Path inputDir) {
        try {
            Files.createDirectories(inputDir); // no-op when present; recreates after deletion
            return inputDir.register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
        } catch (IOException e) {
            log.error("Cannot (re-)register watch on {}: {}", inputDir, e.getMessage());
            return null;
        }
    }

    /**
     * Full directory rescan after OVERFLOW: every candidate file currently on disk is pushed
     * through the debouncer. Processing is idempotent-by-location (files move out of input),
     * so double-processing a file we DID see is harmless.
     */
    private void rescan(Path inputDir) {
        try (Stream<Path> files = Files.list(inputDir)) {
            files.filter(Files::isRegularFile)
                 .forEach(handler::schedule);
        } catch (IOException e) {
            log.error("Rescan of {} failed: {}", inputDir, e.getMessage());
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
