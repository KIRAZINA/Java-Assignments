package app.metrics;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4 verification: boots the REAL Spring context and proves the custom Micrometer meters
 * are registered and exposed through {@code /actuator/metrics} after live traffic.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CacheMetricsActuatorTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void customMetricsAreExposedThroughActuatorAfterLiveTraffic() {
        // Generate real traffic: one miss (external fetch) followed by one hit.
        assertEquals(HttpStatus.OK, rest.getForEntity("/api/data?query=actuator", String.class).getStatusCode());
        assertEquals(HttpStatus.OK, rest.getForEntity("/api/data?query=actuator", String.class).getStatusCode());

        // Counter, tagged by outcome, must be queryable...
        ResponseEntity<String> counter =
                rest.getForEntity("/actuator/metrics/cache.requests.total?tag=result:hit", String.class);
        assertEquals(HttpStatus.OK, counter.getStatusCode());
        assertTrue(counter.getBody().contains("cache.requests.total"),
                () -> "counter missing from actuator: " + counter.getBody());
        assertTrue(counter.getBody().contains("COUNT"),
                () -> "hit count not recorded: " + counter.getBody());

        // ...the external-latency timer must exist after an upstream call...
        ResponseEntity<String> timer =
                rest.getForEntity("/actuator/metrics/" + CacheMetrics.EXTERNAL_LATENCY_TIMER, String.class);
        assertEquals(HttpStatus.OK, timer.getStatusCode());
        assertTrue(timer.getBody().contains(CacheMetrics.EXTERNAL_LATENCY_TIMER));

        // ...the in-flight gauge must report the now-empty single-flight map...
        ResponseEntity<String> inflight =
                rest.getForEntity("/actuator/metrics/" + CacheMetrics.INFLIGHT_GAUGE, String.class);
        assertEquals(HttpStatus.OK, inflight.getStatusCode());
        assertTrue(inflight.getBody().contains("0.0"),
                () -> "in-flight gauge body: " + inflight.getBody());

        // ...and the breaker gauge must be registered (CLOSED = 0.0 on a healthy context).
        ResponseEntity<String> gauge =
                rest.getForEntity("/actuator/metrics/" + CacheMetrics.BREAKER_STATE_GAUGE, String.class);
        assertEquals(HttpStatus.OK, gauge.getStatusCode());
        assertTrue(gauge.getBody().contains("0.0"), () -> "gauge body: " + gauge.getBody());
    }
}
