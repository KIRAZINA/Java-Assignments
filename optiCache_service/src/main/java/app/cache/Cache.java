package app.cache;

/**
 * Minimal cache abstraction. {@link #getStale(Object)} powers stale-while-revalidate:
 * it returns the last-known value for a key even after TTL expiry, without touching
 * hit/miss statistics (the caller decides how to account for a stale serve).
 */
public interface Cache<K, V> {
    V get(K key);

    /** Last-known value regardless of expiry (stale-while-revalidate rescue path). */
    default V getStale(K key) {
        return null;
    }

    void put(K key, V value);
    void invalidate(K key);
    CacheStats getStats();
    Object lockForKey(K key);
}
