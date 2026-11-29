package app.config;

import app.cache.Cache;
import app.cache.LRUCache;
import app.metrics.CacheMetrics;
import app.resilience.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class CacheConfiguration {
    private final CacheProperties cacheProperties;
    private final ResilienceProperties resilienceProperties;

    public CacheConfiguration(CacheProperties cacheProperties,
                              ResilienceProperties resilienceProperties) {
        this.cacheProperties = cacheProperties;
        this.resilienceProperties = resilienceProperties;
    }

    /**
     * Builds the query cache honouring the dual-TTL configuration:
     * {@code useAccessTtl=true} activates the DUAL policy where the write TTL
     * ({@code ttlSeconds}) is a hard age ceiling AND entries additionally expire after
     * {@code accessTtlSeconds} of idle time.
     */
    @Bean
    public Cache<String, String> queryCache() {
        long maxStaleTtlSeconds = cacheProperties.getMaxStaleTtlSeconds();
        if (cacheProperties.isUseAccessTtl()) {
            return new LRUCache<>(cacheProperties.getMaxSize(),
                    cacheProperties.getTtlSeconds(),
                    cacheProperties.getAccessTtlSeconds(),
                    maxStaleTtlSeconds);
        }
        return new LRUCache<>(cacheProperties.getMaxSize(),
                cacheProperties.getTtlSeconds(),
                LRUCache.ExpirationPolicy.WRITE,
                maxStaleTtlSeconds);
    }

    @Bean
    public CircuitBreaker circuitBreaker() {
        return new CircuitBreaker(resilienceProperties.getFailureThreshold(),
                resilienceProperties.getCooldownMs());
    }

    @Bean
    public CacheMetrics cacheMetrics(MeterRegistry meterRegistry) {
        return new CacheMetrics(meterRegistry);
    }
}
