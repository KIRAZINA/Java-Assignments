package app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "cache")
public class CacheProperties {
    private int maxSize = 100;
    /** Hard freshness ceiling (write TTL), seconds. */
    private long ttlSeconds = 300;
    /**
     * When true, entries additionally expire after {@code accessTtlSeconds} of idle time.
     * Hot keys stay alive as long as they keep being read; the write TTL still bounds
     * maximum data age (see LRUCache.DUAL policy).
     */
    private boolean useAccessTtl = false;
    private long accessTtlSeconds = 60;
    /** Per-request timeout applied to coalesced external fetches. */
    private long coalesceTimeoutMs = 2000;

    public int getMaxSize() {
        return maxSize;
    }

    public void setMaxSize(int maxSize) {
        this.maxSize = maxSize;
    }

    public long getTtlSeconds() {
        return ttlSeconds;
    }

    public void setTtlSeconds(long ttlSeconds) {
        this.ttlSeconds = ttlSeconds;
    }

    public boolean isUseAccessTtl() {
        return useAccessTtl;
    }

    public void setUseAccessTtl(boolean useAccessTtl) {
        this.useAccessTtl = useAccessTtl;
    }

    public long getAccessTtlSeconds() {
        return accessTtlSeconds;
    }

    public void setAccessTtlSeconds(long accessTtlSeconds) {
        this.accessTtlSeconds = accessTtlSeconds;
    }

    public long getCoalesceTimeoutMs() {
        return coalesceTimeoutMs;
    }

    public void setCoalesceTimeoutMs(long coalesceTimeoutMs) {
        this.coalesceTimeoutMs = coalesceTimeoutMs;
    }
}
