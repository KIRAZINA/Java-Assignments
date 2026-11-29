package app.cache;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe LRU cache built from scratch on {@link ConcurrentHashMap} semantics via an
 * access-ordered {@link LinkedHashMap}. No Caffeine, no Redis, no Spring caching abstractions.
 *
 * <h2>Dual TTL policies (Task 2)</h2>
 * <p>"Expiration" is not one concept. This cache supports three policies:</p>
 * <ul>
 *   <li><b>WRITE</b> — an entry dies {@code writeTtl} after it was created. Guarantees an upper
 *       bound on data age; the classic "cache for N seconds" behaviour.</li>
 *   <li><b>ACCESS</b> — an entry dies {@code ttl} of <em>idle time</em> since its last read.
 *       Hot data stays alive indefinitely; cold data evicts itself.</li>
 *   <li><b>DUAL</b> — BOTH checks apply at once:
 *       {@code expired = (age > writeTtl) OR (idle > accessTtl)}. This is the production-grade
 *       combination: Access TTL keeps frequently-read "hot" keys alive far longer than their
 *       write TTL would allow, while Write TTL still acts as a HARD freshness ceiling so no key
 *       can serve unbounded-old data merely because someone keeps reading it.</li>
 * </ul>
 *
 * <h2>Stale-while-revalidate support</h2>
 * <p>Expired entries are <em>logically</em> dead ({@link #get(Object)} counts a miss and returns
 * null) but are deliberately NOT removed from the store on read. {@link #getStale(Object)} can
 * therefore resurrect the last-known value when the upstream API is failing — the cornerstone
 * of graceful degradation.</p>
 *
 * <h2>Bounded stale retention (Task 3.1)</h2>
 * <p>Graceful degradation must not become unbounded data staleness. An entry may be served stale
 * only while its age since creation is at most {@code ttl + maxStaleTtl}. Once that deadline is
 * exceeded, {@link #getStale(Object)} treats the value as permanently dead, removes it
 * physically, and returns null. The maximum data age is therefore bounded even during a long
 * upstream outage, regardless of cache capacity pressure.</p>
 */
public class LRUCache<K, V> implements Cache<K, V> {
    /** Default stale retention window when callers use the legacy constructors. */
    public static final long DEFAULT_MAX_STALE_TTL_SECONDS = 60;

    private final int maxSize;
    /** Write TTL in nanos (also the hard-limit TTL in DUAL mode). */
    private final long ttlNanos;
    /** Access (idle) TTL in nanos — only consulted in DUAL mode. */
    private final long accessTtlNanos;
    /** Maximum additional age after write TTL during which a value may still be served stale. */
    private final long maxStaleTtlNanos;
    /** Absolute age cutoff ({@code ttl + maxStaleTtl}) in nanos. */
    private final long staleCutoffNanos;
    private final ExpirationPolicy expirationPolicy;
    private final Map<K, CacheEntry<V>> store;
    private final Object storeLock = new Object();
    private final ConcurrentHashMap<K, Object> keyLocks = new ConcurrentHashMap<>();
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();

    /**
     * Expiration policy: determines how entries are expired.
     * WRITE: expired based on creation time
     * ACCESS: expired based on last access time
     * DUAL: expired when EITHER the write limit or the idle limit is exceeded
     */
    public enum ExpirationPolicy {
        WRITE, ACCESS, DUAL
    }

    public LRUCache(int maxSize, long ttlSeconds) {
        this(maxSize, ttlSeconds, ExpirationPolicy.WRITE);
    }

    public LRUCache(int maxSize, long ttlSeconds, ExpirationPolicy expirationPolicy) {
        this(maxSize, ttlSeconds, expirationPolicy, ttlSeconds,
                DEFAULT_MAX_STALE_TTL_SECONDS);
    }

    /**
     * Explicit stale-retention constructor for a WRITE/ACCESS policy.
     *
     * @param maxStaleTtlSeconds additional seconds after TTL during which stale data is allowed;
     *                           0 means stale data is never served
     */
    public LRUCache(int maxSize, long ttlSeconds, ExpirationPolicy expirationPolicy,
                    long maxStaleTtlSeconds) {
        this(maxSize, ttlSeconds, expirationPolicy, ttlSeconds, maxStaleTtlSeconds);
    }

    /** Same as {@link #LRUCache(int, long, ExpirationPolicy, long)}, with the policy last. */
    public LRUCache(int maxSize, long ttlSeconds, long maxStaleTtlSeconds,
                    ExpirationPolicy expirationPolicy) {
        this(maxSize, ttlSeconds, expirationPolicy, ttlSeconds, maxStaleTtlSeconds);
    }

    /**
     * Dual-TTL constructor: entries expire when they are older than {@code writeTtlSeconds}
     * (hard limit) OR idle longer than {@code accessTtlSeconds}.
     */
    public LRUCache(int maxSize, long writeTtlSeconds, long accessTtlSeconds) {
        this(maxSize, writeTtlSeconds, ExpirationPolicy.DUAL, accessTtlSeconds,
                DEFAULT_MAX_STALE_TTL_SECONDS);
    }

    /**
     * Dual-TTL constructor with an explicit bounded stale-retention window.
     *
     * @param maxStaleTtlSeconds additional seconds after the write TTL during which stale data
     *                           may be served
     */
    public LRUCache(int maxSize, long writeTtlSeconds, long accessTtlSeconds,
                    long maxStaleTtlSeconds) {
        this(maxSize, writeTtlSeconds, ExpirationPolicy.DUAL, accessTtlSeconds,
                maxStaleTtlSeconds);
    }

    private LRUCache(int maxSize, long ttlSeconds, ExpirationPolicy expirationPolicy,
                     long accessTtlSeconds, long maxStaleTtlSeconds) {
        if (maxSize <= 0) {
            throw new IllegalArgumentException("maxSize must be positive");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds must be positive");
        }
        if (accessTtlSeconds <= 0) {
            throw new IllegalArgumentException("accessTtlSeconds must be positive");
        }
        if (maxStaleTtlSeconds < 0) {
            throw new IllegalArgumentException("maxStaleTtlSeconds must not be negative");
        }
        this.maxSize = maxSize;
        this.ttlNanos = ttlSeconds * 1_000_000_000L;
        this.accessTtlNanos = accessTtlSeconds * 1_000_000_000L;
        this.maxStaleTtlNanos = maxStaleTtlSeconds * 1_000_000_000L;
        this.staleCutoffNanos = ttlNanos > Long.MAX_VALUE - maxStaleTtlNanos
                ? Long.MAX_VALUE
                : ttlNanos + maxStaleTtlNanos;
        this.expirationPolicy = expirationPolicy;
        // LinkedHashMap with access-order (true = LRU ordering)
        this.store = new LinkedHashMap<K, CacheEntry<V>>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, CacheEntry<V>> eldest) {
                // Let the cache decide eviction, not automatic removal
                return false;
            }
        };
    }

    @Override
    public V get(K key) {
        if (key == null) {
            return null;
        }
        long now = System.nanoTime();
        synchronized (storeLock) {
            CacheEntry<V> entry = store.get(key);
            if (entry == null) {
                misses.incrementAndGet();
                return null;
            }
            if (isExpired(entry, now)) {
                // Task 3: keep the corpse! Stale-while-revalidate needs the last-known value
                // when upstream fails, so expiry is logical (counted as a miss) not physical.
                misses.incrementAndGet();
                return null;
            }
            entry.access(now);
            hits.incrementAndGet();
            return entry.getValue();
        }
    }

    @Override
    public V getStale(K key) {
        if (key == null) {
            return null;
        }
        long now = System.nanoTime();
        synchronized (storeLock) {
            CacheEntry<V> entry = store.get(key);
            if (entry == null) {
                return null;
            }
            long age = now - entry.getCreatedAtNanos();
            if (age > staleCutoffNanos) {
                // The SWR grace window is over. Remove the corpse so memory is reclaimed and
                // the next caller cannot accidentally resurrect arbitrarily old data.
                store.remove(key);
                evictions.incrementAndGet();
                return null;
            }
            // Deliberately NO freshness stats — this is the SWR rescue path, but it is bounded.
            entry.access(now);
            return entry.getValue();
        }
    }

    @Override
    public void put(K key, V value) {
        if (key == null || value == null) {
            return;
        }
        long now = System.nanoTime();
        synchronized (storeLock) {
            store.put(key, new CacheEntry<>(value, now));
            evictIfNeeded();
        }
    }

    @Override
    public void invalidate(K key) {
        if (key == null) {
            return;
        }
        synchronized (storeLock) {
            store.remove(key);
        }
        // Clean up the lock to prevent memory leak
        keyLocks.remove(key);
    }

    @Override
    public CacheStats getStats() {
        return new CacheStats(hits.get(), misses.get(), evictions.get());
    }

    @Override
    public Object lockForKey(K key) {
        return keyLocks.computeIfAbsent(key, k -> new Object());
    }

    /**
     * Determines if a cache entry has expired based on configured policy.
     * In DUAL mode the write TTL acts as a hard age ceiling while the access TTL bounds idle
     * time — either one firing expires the entry.
     */
    private boolean isExpired(CacheEntry<V> entry, long now) {
        return switch (expirationPolicy) {
            case WRITE -> now - entry.getCreatedAtNanos() >= ttlNanos;
            case ACCESS -> now - entry.getLastAccessedAtNanos() >= ttlNanos;
            case DUAL -> now - entry.getCreatedAtNanos() >= ttlNanos
                    || now - entry.getLastAccessedAtNanos() >= accessTtlNanos;
        };
    }

    /**
     * Evicts the least recently used entry when cache exceeds maxSize.
     */
    private void evictIfNeeded() {
        while (store.size() > maxSize) {
            K eldestKey = store.keySet().iterator().next();
            store.remove(eldestKey);
            evictions.incrementAndGet();
        }
    }
}
