package app.metrics;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.1 unit coverage for the observability additions: foreground coalescing vs background
 * SWR deduplication, timeout/cancellation outcomes, in-flight gauge, and latency distribution.
 */
class CacheMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CacheMetrics metrics = new CacheMetrics(registry);

    @Test
    void distinguishesForegroundCoalescingFromBackgroundSwrDeduplication() {
        metrics.incrementRequest("coalesced");
        metrics.incrementSwrDeduplicated();

        assertEquals(1.0, metrics.requestCount("coalesced"), 0.001);
        assertEquals(1.0, metrics.requestCount(CacheMetrics.SWR_DEDUPLICATED_RESULT), 0.001);
    }

    @Test
    void recordsTimeoutAndCancellationOutcomes() {
        metrics.recordUpstreamTimeout();
        metrics.recordUpstreamCancellation(true);
        metrics.recordUpstreamCancellation(false);

        assertEquals(1.0, metrics.upstreamTimeoutCount(), 0.001);
        assertEquals(1.0, metrics.upstreamCancellationCount("cancelled"), 0.001);
        assertEquals(1.0, metrics.upstreamCancellationCount("not_cancelled"), 0.001);
    }

    @Test
    void inFlightGaugeTracksLiveMapSize() {
        Map<String, String> inFlight = new ConcurrentHashMap<>();
        metrics.registerInFlightGauge(inFlight);
        assertEquals(0.0, metrics.inFlightSize(), 0.001);

        inFlight.put("alpha", "first");
        inFlight.put("beta", "second");
        assertEquals(2.0, metrics.inFlightSize(), 0.001);

        inFlight.remove("alpha");
        assertEquals(1.0, metrics.inFlightSize(), 0.001);
    }

    @Test
    void externalCallTimerRecordsLatencyDistribution() {
        Timer.Sample sample = metrics.startExternalCall();
        metrics.recordExternalCall(sample);

        assertEquals(1, metrics.externalCallCount());
        Timer timer = registry.get(CacheMetrics.EXTERNAL_LATENCY_TIMER).timer();
        assertEquals(1, timer.count());
        assertTrue(timer.takeSnapshot().percentileValues().length > 0,
                "timer should publish percentile distribution points");
    }
}
