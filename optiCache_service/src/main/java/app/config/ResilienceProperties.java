package app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Resilience tuning: circuit breaker thresholds and stale-while-revalidate behaviour.
 */
@ConfigurationProperties(prefix = "resilience")
public class ResilienceProperties {
    /** Consecutive upstream failures that trip the breaker to OPEN. */
    private int failureThreshold = 3;
    /** Milliseconds the breaker stays OPEN before admitting one HALF_OPEN probe. */
    private long cooldownMs = 5000;

    public int getFailureThreshold() {
        return failureThreshold;
    }

    public void setFailureThreshold(int failureThreshold) {
        this.failureThreshold = failureThreshold;
    }

    public long getCooldownMs() {
        return cooldownMs;
    }

    public void setCooldownMs(long cooldownMs) {
        this.cooldownMs = cooldownMs;
    }
}
