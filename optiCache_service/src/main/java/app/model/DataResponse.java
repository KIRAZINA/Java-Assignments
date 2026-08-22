package app.model;

import app.model.CacheStatus;

public final class DataResponse {
    private final String query;
    private final String data;
    private final boolean cached;
    private final long timestamp;
    private final CacheStatus cacheStatus;

    public DataResponse(String query, String data, boolean cached, long timestamp) {
        this(query, data, cached, timestamp, cached ? CacheStatus.HIT : CacheStatus.MISS);
    }

    public DataResponse(String query, String data, boolean cached, long timestamp, CacheStatus cacheStatus) {
        this.query = query;
        this.data = data;
        this.cached = cached;
        this.timestamp = timestamp;
        this.cacheStatus = cacheStatus;
    }

    public String getQuery() {
        return query;
    }

    public String getData() {
        return data;
    }

    public boolean isCached() {
        return cached;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public CacheStatus getCacheStatus() {
        return cacheStatus;
    }
}
