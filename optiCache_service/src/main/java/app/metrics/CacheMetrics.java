package app.metrics;

import app.resilience.CircuitBreaker;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Micrometer integration for the cache stack (Task 4).
 *
 * <p>Metrics exposed at {@code /actuator/metrics}:</p>
 * <ul>
 *   <li>{@code cache.requests.total} — counter tagged with {@code result=hit|miss|coalesced|stale},
 *       so dashboards can plot hit ratio AND stampede-protection effectiveness in one query.</li>
 *   <li>{@code cache.external.api.latency} — timer around the upstream call; percentiles here are
 *       usually what pages the on-call engineer before users notice.</li>
 *   <li>{@code circuit.breaker.state} — gauge, 0=CLOSED / 1=OPEN / 2=HALF_OPEN; alerting on
 *       {@code > 0} for more than a cooldown period means a downstream is genuinely down.</li>
 * </ul>
 *
 * <p>Plain unit tests construct this with a {@link NoopMeterRegistry}, which keeps the
 * production code path identical while costing nothing. Integration tests may pass a
 * {@code SimpleMeterRegistry} and assert on recorded values directly.</p>
 */
public class CacheMetrics {

    public static final String REQUESTS_COUNTER = "cache.requests.total";
    public static final String EXTERNAL_LATENCY_TIMER = "cache.external.api.latency";
    public static final String BREAKER_STATE_GAUGE = "circuit.breaker.state";

    private final MeterRegistry registry;

    /** Production wiring: registers against Spring Boot's shared MeterRegistry. */
    public CacheMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** Test/no-op wiring: an isolated registry nobody inspects. */
    public static CacheMetrics noop() {
        return new CacheMetrics(new SimpleMeterRegistry());
    }

    /**
     * Counts one request with its outcome.
     *
     * @param result one of hit / miss / coalesced / stale
     */
    public void incrementRequest(String result) {
        registry.counter(REQUESTS_COUNTER, Tags.of(Tag.of("result", result))).increment();
    }

    /** Begins timing an external API call; pair with {@link #recordExternalCall(Timer.Sample)}. */
    public Timer.Sample startExternalCall() {
        return Timer.start(registry);
    }

    public void recordExternalCall(Timer.Sample sample) {
        sample.stop(registry.timer(EXTERNAL_LATENCY_TIMER));
    }

    /** Registers (idempotently) a gauge tracking the breaker's state ordinal. */
    public void registerCircuitBreakerGauge(CircuitBreaker breaker) {
        Gauge.builder(BREAKER_STATE_GAUGE, breaker, CircuitBreaker::getStateOrdinal)
                .description("0=CLOSED, 1=OPEN, 2=HALF_OPEN")
                .register(registry);
    }

    // ---------- test helpers ----------

    /** Number of external calls timed so far. */
    public long externalCallCount() {
        return registry.get(EXTERNAL_LATENCY_TIMER).timer().count();
    }

    /** Value the breaker gauge currently reports (0/1/2). */
    public double breakerStateValue() {
        return registry.get(BREAKER_STATE_GAUGE).gauge().value();
    }

    /** Total counted requests carrying the given outcome tag. */
    public double requestCount(String result) {
        return registry.get(REQUESTS_COUNTER).tag("result", result).counter().count();
    }

    /** Exposed for actuator-style assertions in integration tests. */
    public MeterRegistry getRegistry() {
        return registry;
    }
}
