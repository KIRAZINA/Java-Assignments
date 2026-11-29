package app.metrics;

import app.resilience.CircuitBreaker;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.Map;

/**
 * Micrometer integration for the cache stack.
 *
 * <p>Metrics exposed at {@code /actuator/metrics}:</p>
 * <ul>
 *   <li>{@code cache.requests.total} — counter tagged with
 *       {@code result=hit|miss|coalesced|stale|stale_deduplicated}. {@code coalesced} counts a
 *       foreground caller sharing another caller's in-flight fetch; {@code stale_deduplicated}
 *       counts a caller that reused an existing background SWR refresh.</li>
 *   <li>{@code cache.external.api.latency} — timer around every upstream call, with published
 *       p50/p95/p99 percentiles and a percentile histogram.</li>
 *   <li>{@code cache.inflight.size} — gauge of the current single-flight map size.</li>
 *   <li>{@code cache.upstream.timeouts.total} — timed-out upstream attempts.</li>
 *   <li>{@code cache.upstream.cancellations.total} — cancellation attempts tagged
 *       {@code result=cancelled|not_cancelled}, making the cancellation rate observable.</li>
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
    public static final String INFLIGHT_GAUGE = "cache.inflight.size";
    public static final String UPSTREAM_TIMEOUTS_COUNTER = "cache.upstream.timeouts.total";
    public static final String UPSTREAM_CANCELLATIONS_COUNTER = "cache.upstream.cancellations.total";
    /** Request-result tag for a caller that reused an existing background SWR refresh. */
    public static final String SWR_DEDUPLICATED_RESULT = "stale_deduplicated";

    private final MeterRegistry registry;
    private final Timer externalCallTimer;

    /** Production wiring: registers against Spring Boot's shared MeterRegistry. */
    public CacheMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.externalCallTimer = Timer.builder(EXTERNAL_LATENCY_TIMER)
                .description("Latency distribution of external upstream calls")
                .publishPercentiles(0.5, 0.95, 0.99)
                .publishPercentileHistogram()
                .register(registry);
    }

    /** Test/no-op wiring: an isolated registry nobody inspects. */
    public static CacheMetrics noop() {
        return new CacheMetrics(new SimpleMeterRegistry());
    }

    /**
     * Counts one request with its outcome.
     *
     * @param result one of hit / miss / coalesced / stale / stale_deduplicated
     */
    public void incrementRequest(String result) {
        registry.counter(REQUESTS_COUNTER, Tags.of(Tag.of("result", result))).increment();
    }

    /**
     * Counts a caller that piggybacked on an existing background SWR refresh. This is deliberately
     * distinct from a foreground coalesced request, which shares another caller's in-flight fetch.
     */
    public void incrementSwrDeduplicated() {
        incrementRequest(SWR_DEDUPLICATED_RESULT);
    }

    /** Begins timing an external API call; pair with {@link #recordExternalCall(Timer.Sample)}. */
    public Timer.Sample startExternalCall() {
        return Timer.start(registry);
    }

    public void recordExternalCall(Timer.Sample sample) {
        sample.stop(externalCallTimer);
    }

    /** Records one upstream attempt that lost the race with its deadline. */
    public void recordUpstreamTimeout() {
        registry.counter(UPSTREAM_TIMEOUTS_COUNTER).increment();
    }

    /**
     * Records the result of trying to interrupt a timed-out upstream task. Tracking both outcomes
     * makes the cancellation success rate observable rather than assuming cancellation always works.
     */
    public void recordUpstreamCancellation(boolean cancelled) {
        registry.counter(UPSTREAM_CANCELLATIONS_COUNTER,
                Tags.of(Tag.of("result", cancelled ? "cancelled" : "not_cancelled"))).increment();
    }

    /** Registers (idempotently) a gauge of the live single-flight map size. */
    public void registerInFlightGauge(Map<?, ?> inFlight) {
        Gauge.builder(INFLIGHT_GAUGE, inFlight, map -> map.size())
                .description("Number of in-flight single-flight upstream loads")
                .register(registry);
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

    /** Total counted requests carrying the given outcome tag (0 when the tag is absent). */
    public double requestCount(String result) {
        var counter = registry.find(REQUESTS_COUNTER).tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
    }

    /** Current value of the single-flight size gauge. */
    public double inFlightSize() {
        return registry.get(INFLIGHT_GAUGE).gauge().value();
    }

    public double upstreamTimeoutCount() {
        var counter = registry.find(UPSTREAM_TIMEOUTS_COUNTER).counter();
        return counter == null ? 0.0 : counter.count();
    }

    public double upstreamCancellationCount(String result) {
        var counter = registry.find(UPSTREAM_CANCELLATIONS_COUNTER)
                .tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
    }

    /** Exposed for actuator-style assertions in integration tests. */
    public MeterRegistry getRegistry() {
        return registry;
    }
}
