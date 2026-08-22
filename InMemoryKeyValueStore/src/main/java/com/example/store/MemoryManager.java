package com.example.store;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Implements the store's memory-budget policy. This is intentionally a separate collaborator
 * of {@link InMemoryKeyValueStore} so the memory policy can be reasoned about (and tested)
 * independently of the concurrency primitives.
 *
 * <h2>Soft memory limit</h2>
 * <p>TTL-only expiry is insufficient: a store can hold a billion non-expired 1KB values and
 * still OOM. We therefore track an <em>approximate</em> byte budget
 * ({@code maxMemoryBytes}, default 100&nbsp;MB) and, whenever the budget is exceeded, evict
 * entries in <strong>LRU</strong> order (least-recently-accessed first) until we are back
 * under budget.</p>
 *
 * <h2>Approximate sizing</h2>
 * <p>We never walk the object graph with {@code java.lang.instrument}. Instead we approximate
 * each entry as {@code keyBytes + valueBytes + ENTRY_OVERHEAD}. Values are sized by
 * serializing them to JSON (a deliberately rough upper bound that also transparently exercises
 * any custom Gson {@code TypeAdapter} the caller registered). The estimate is conservative
 * enough to trigger eviction before real heap pressure, which is exactly what we want.</p>
 *
 * <h2>Weak references</h2>
 * <p>When {@code useWeakReferences} is enabled the store itself stores values inside
 * {@link WeakReference}s, so the GC may reclaim large values under heap pressure even before
 * their TTL expires. This class only tracks the accounting; the weak-ref plumbing lives in
 * {@link InMemoryKeyValueStore.Entry}.</p>
 *
 * <h2>Memory pressure alerts</h2>
 * <p>{@link #getMemoryPressure()} returns usage as a percentage of the limit; whenever a
 * mutating operation observes pressure &gt; 80% we emit a single WARNING log.</p>
 *
 * @param <K> key type
 * @param <V> value type
 * @author Java Assignments Team
 * @version 4.0
 */
public class MemoryManager<K, V> {

    private static final Logger LOGGER = Logger.getLogger(MemoryManager.class.getName());

    /** Rough fixed overhead per entry (object header, refs, metadata). */
    public static final long ENTRY_OVERHEAD = 96L;

    /** Default soft limit: 100 MB. */
    public static final long DEFAULT_MAX_MEMORY_BYTES = 100L * 1024 * 1024;

    /** Pressure level above which we log a WARNING. */
    private static final double PRESSURE_ALERT_THRESHOLD = 0.80;

    private final long maxMemoryBytes;
    private final boolean useWeakReferences;

    /** Approximate bytes currently "owned" by the store (estimate). */
    private volatile long totalBytes;

    /** Per-key approximate size, used both for accounting and for LRU eviction scoring. */
    private final ConcurrentHashMap<K, Long> entrySize = new ConcurrentHashMap<>();

    /** Per-key last-access epoch millis, used to select LRU victims. */
    private final ConcurrentHashMap<K, Long> lastAccess = new ConcurrentHashMap<>();

    /** Gson instance used solely for approximate value sizing (via toJson). */
    private com.google.gson.Gson sizingGson;

    /**
     * @param maxMemoryBytes     soft limit in bytes
     * @param useWeakReferences   whether the owning store keeps values in weak references
     * @param sizingGson         a Gson used to approximate value byte size
     */
    public MemoryManager(long maxMemoryBytes, boolean useWeakReferences, com.google.gson.Gson sizingGson) {
        this.maxMemoryBytes = maxMemoryBytes;
        this.useWeakReferences = useWeakReferences;
        this.sizingGson = sizingGson;
    }

    public long getMaxMemoryBytes() {
        return maxMemoryBytes;
    }

    public boolean isUsingWeakReferences() {
        return useWeakReferences;
    }

    /**
     * Approximates the on-heap footprint of a single key/value pair.
     *
     * @param key   the key
     * @param value the value (may be null if a weak ref was already collected)
     * @return approximate bytes
     */
    public long estimateSize(K key, V value) {
        long keyBytes = key == null ? 0 : key.toString().length() * 2L;
        long valueBytes;
        if (value == null) {
            valueBytes = 0;
        } else {
            // Serializing gives a conservative upper bound and also honours custom adapters.
            try {
                valueBytes = sizingGson.toJson(value).length() * 2L;
            } catch (RuntimeException e) {
                // If sizing fails (e.g. a misbehaving custom serializer), fall back to identity hash size.
                valueBytes = 64L;
            }
        }
        return keyBytes + valueBytes + ENTRY_OVERHEAD;
    }

    /**
     * Accounts for a newly inserted (or replaced) entry.
     *
     * @param key    the key
     * @param value  the value
     * @param now    current access timestamp
     */
    public void registerInsert(K key, V value, long now) {
        long size = estimateSize(key, value);
        Long prev = entrySize.put(key, size);
        if (prev != null) {
            totalBytes -= prev;
        }
        totalBytes += size;
        lastAccess.put(key, now);
    }

    /**
     * Removes accounting for a key that has been deleted or evicted.
     *
     * @param key the key
     */
    public void unregister(K key) {
        Long removed = entrySize.remove(key);
        if (removed != null) {
            totalBytes -= removed;
        }
        lastAccess.remove(key);
    }

    /** Records a read access for LRU bookkeeping. */
    public void touch(K key, long now) {
        lastAccess.put(key, now);
    }

    /**
     * @return current estimated usage as a percentage (0.0 - 100.0) of the soft limit
     */
    public double getMemoryPressure() {
        if (maxMemoryBytes <= 0) {
            return 0.0;
        }
        return Math.min(100.0, (totalBytes * 100.0) / maxMemoryBytes);
    }

    public long getEstimatedUsedBytes() {
        return totalBytes;
    }

    /**
     * If the store is over budget, evicts entries in LRU order until under budget (or until
     * nothing removable remains). Evicted entries are passed to {@code onEvict} so the caller
     * can remove them from the backing map; this keeps the MemoryManager free of any reference
     * to the store's {@link ConcurrentHashMap}.
     *
     * @param onEvict callback invoked with each key to evict; returns true if the key was
     *                still present and got removed, false if it was already gone
     * @return number of entries evicted
     */
    public int enforceLimit(java.util.function.Function<K, Boolean> onEvict) {
        if (totalBytes <= maxMemoryBytes) {
            return 0;
        }

        int evicted = 0;
        // Snapshot keys in LRU order (oldest access first).
        List<Map.Entry<K, Long>> ordered = new ArrayList<>(lastAccess.entrySet());
        ordered.sort(Comparator.comparingLong(Map.Entry::getValue));

        for (Map.Entry<K, Long> e : ordered) {
            if (totalBytes <= maxMemoryBytes) {
                break;
            }
            if (onEvict.apply(e.getKey())) {
                evicted++;
            }
        }

        maybeAlert();
        return evicted;
    }

    /** Logs a WARNING the moment pressure crosses the 80% threshold. */
    public void maybeAlert() {
        double pressure = getMemoryPressure();
        if (pressure > PRESSURE_ALERT_THRESHOLD * 100.0) {
            LOGGER.warning(() -> String.format(
                    "Memory pressure at %.1f%% (used ~%d / limit %d bytes). Consider eviction or a higher limit.",
                    pressure, totalBytes, maxMemoryBytes));
        }
    }

    /** Clears all accounting (used when the owning store is cleared). */
    public void reset() {
        totalBytes = 0;
        entrySize.clear();
        lastAccess.clear();
    }

    /** Updates the Gson used for approximate value sizing (e.g. after a custom adapter is registered). */
    public void setSizingGson(com.google.gson.Gson gson) {
        this.sizingGson = gson;
    }
}
