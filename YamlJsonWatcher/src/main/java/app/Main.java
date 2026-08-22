package app;

import app.config.AppConfig;
import app.config.ConfigLoader;
import app.watcher.DirectoryWatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Application entry point for the YamlJsonWatcher daemon.
 *
 * <p>Start-up sequence:
 * <ol>
 *   <li>Load configuration from {@code config.yaml} + environment overrides.</li>
 *   <li>Register a JVM shutdown hook for graceful termination (Task 4).</li>
 *   <li>Start the {@link DirectoryWatcher} on the main thread (blocks until stopped).</li>
 * </ol>
 *
 * <h2>SIGTERM handling</h2>
 * <p>{@code docker stop} / {@code systemctl stop} / Ctrl-C all deliver SIGTERM, which the JVM
 * turns into a shutdown-hook thread. The hook invokes {@link DirectoryWatcher#shutdown()}:
 * no new events are accepted, the {@code WatchService} is closed to unblock the poll loop,
 * and in-flight conversions drain before the JVM exits — no files left in "processing limbo",
 * no leaked file handles.</p>
 */
public class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) {
        log.info("=== YamlJsonWatcher starting ===");

        AppConfig        config  = new ConfigLoader().load();
        DirectoryWatcher watcher = new DirectoryWatcher(config);

        // Task 4: graceful shutdown on SIGTERM / Ctrl-C. The hook runs on a JVM-managed
        // thread; shutdown() is idempotent and safe to call while the loop is parked in poll().
        Runtime.getRuntime().addShutdownHook(new Thread(() -> watcher.shutdown(), "shutdown-hook"));

        // Block the main thread; the watch loop runs here until shutdown completes.
        watcher.run();

        log.info("=== YamlJsonWatcher stopped ===");
    }
}
