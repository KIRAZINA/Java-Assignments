package minigit.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lock-free operation metrics for the Git service.
 *
 * <h2>Why {@link LongAdder}?</h2>
 * <p>A single {@code volatile long} counter forces every increment to contend on the same cache
 * line. Under concurrent push/load traffic that becomes the bottleneck. {@link LongAdder} keeps a
 * striped set of cells and only sums them on read, so hot write paths stay contention-free.</p>
 *
 * <p>Operations slower than {@link #SLOW_THRESHOLD_MS} are additionally counted in
 * {@code slow_operations} — production version-control systems (GitHub's Spanner-backed stack,
 * GitLab's Gitaly) expose exactly this class of latency histogram.</p>
 */
public class StorageMetrics {

    /** Operations slower than this many milliseconds are flagged as slow. */
    public static final long SLOW_THRESHOLD_MS = 100L;

    private final LongAdder objectsStored = new LongAdder();
    private final LongAdder refsUpdated = new LongAdder();
    private final LongAdder packfilesCreated = new LongAdder();
    private final LongAdder packfilesParsed = new LongAdder();
    private final LongAdder bytesTransferred = new LongAdder();
    private final LongAdder slowOperations = new LongAdder();

    public void recordObjectStored()          { objectsStored.increment(); }
    public void recordRefUpdated()            { refsUpdated.increment(); }
    public void recordPackfileCreated()       { packfilesCreated.increment(); }
    public void recordPackfileParsed()        { packfilesParsed.increment(); }
    public void recordBytes(long n)           { if (n > 0) bytesTransferred.add(n); }

    /**
     * Records an operation duration; flags it as slow when over the threshold.
     *
     * @param elapsedNanos measured duration in nanoseconds
     */
    public void recordDuration(long elapsedNanos) {
        long ms = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        if (ms > SLOW_THRESHOLD_MS) {
            slowOperations.increment();
        }
    }

    /** @return immutable ordered snapshot of all counters. */
    public Map<String, Long> getSummary() {
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("objects_stored", objectsStored.sum());
        m.put("refs_updated", refsUpdated.sum());
        m.put("packfiles_created", packfilesCreated.sum());
        m.put("packfiles_parsed", packfilesParsed.sum());
        m.put("bytes_transferred", bytesTransferred.sum());
        m.put("slow_operations", slowOperations.sum());
        return m;
    }
}
