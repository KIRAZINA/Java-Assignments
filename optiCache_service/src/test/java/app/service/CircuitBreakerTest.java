package app.service;

import app.cache.Cache;
import app.cache.LRUCache;
import app.client.ExternalApiClient;
import app.metrics.CacheMetrics;
import app.model.CacheStatus;
import app.model.DataResponse;
import app.resilience.CircuitBreaker;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

/**
 * Resilience tests (Task 3 + Task 5.3/5.4): circuit-breaker state machine,
 * stale-while-revalidate fallback, and CompletableFuture timeout handling.
 */
class CircuitBreakerTest {

    // ==================== Unit: breaker state machine ====================

    @Test
    void shouldTripOpenAfterThresholdAndRecoverThroughHalfOpen() throws InterruptedException {
        CircuitBreaker breaker = new CircuitBreaker(3, 200);

        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
        assertTrue(breaker.allowRequest());
        breaker.onFailure();
        assertTrue(breaker.allowRequest());
        breaker.onFailure();

        // Two failures < threshold: still CLOSED.
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());

        assertTrue(breaker.allowRequest());
        breaker.onFailure(); // third consecutive failure trips it

        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
        org.junit.jupiter.api.Assertions.assertFalse(breaker.allowRequest(),
                "OPEN circuit must fail fast");

        // A success before the threshold would have reset the count — verify on a fresh one.
        CircuitBreaker resetting = new CircuitBreaker(3, 5_000);
        resetting.onFailure();
        resetting.onFailure();
        assertTrue(resetting.allowRequest());
        resetting.onSuccess();
        resetting.onFailure();
        resetting.onFailure();
        assertEquals(CircuitBreaker.State.CLOSED, resetting.getState(),
                "interleaved success must reset the consecutive-failure count");

        // After cooldown, exactly one probe is admitted; success closes the circuit.
        Thread.sleep(250);
        assertTrue(breaker.allowRequest(), "cooldown elapsed → HALF_OPEN probe allowed");
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState());
        org.junit.jupiter.api.Assertions.assertFalse(breaker.allowRequest(),
                "only ONE probe may run at a time in HALF_OPEN");
        breaker.onSuccess();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
    }

    @Test
    void shouldReturnToOpenImmediatelyWhenHalfOpenProbeFails() throws InterruptedException {
        CircuitBreaker breaker = new CircuitBreaker(1, 100);
        assertTrue(breaker.allowRequest());
        breaker.onFailure(); // threshold 1 → OPEN
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());

        Thread.sleep(150);
        assertTrue(breaker.allowRequest()); // probe
        breaker.onFailure();                 // probe failed → snap back to OPEN
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
        org.junit.jupiter.api.Assertions.assertFalse(breaker.allowRequest());
    }

    // ==================== Integration: SWR through DataService ====================

    /**
     * Task 5.3: populate cache → let entry expire → upstream starts failing.
     * The breaker must trip (threshold 3) while every request still succeeds by serving
     * STALE data instead of propagating the failure.
     */
    @Test
    void shouldServeStaleDataAndTripCircuitWhenUpstreamFails() throws InterruptedException {
        AtomicInteger externalCalls = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        ExternalApiClient client = query -> {
            if (failures.incrementAndGet() > 0) { // always fails once "activated"
                throw new RuntimeException("downstream is having a bad day");
            }
            return "value:" + query;
        };
        // Make the client work for the initial population, then flip to failure mode.
        AtomicInteger goodCalls = new AtomicInteger();
        ExternalApiClient switchable = query -> {
            if (goodCalls.incrementAndGet() == 1) {
                externalCalls.incrementAndGet();
                return "fresh-value:" + query;
            }
            return client.fetchData(query);
        };

        Cache<String, String> cache = new LRUCache<>(10, 1); // 1s write TTL → expires quickly
        CircuitBreaker breaker = new CircuitBreaker(3, 60_000);
        DataService service = new DataService(cache, switchable, breaker,
                CacheMetrics.noop(), 2_000);

        // Populate.
        DataResponse fresh = service.fetchData("product");
        assertEquals("fresh-value:product", fresh.getData());
        assertEquals(CacheStatus.MISS, fresh.getCacheStatus());

        // Expire the entry (logical expiry only — the value stays for SWR).
        Thread.sleep(1100);

        // SWR single-flight means a request arriving while the one refresh is still running does
        // not add another failure. Keep issuing stale reads and let each completed refresh make
        // room for the next foreground attempt until the breaker observes its threshold.
        for (int attempt = 0;
             attempt < 20 && breaker.getState() != CircuitBreaker.State.OPEN;
             attempt++) {
            DataResponse stale = service.fetchData("product");
            int currentAttempt = attempt;
            assertEquals(CacheStatus.STALE, stale.getCacheStatus(),
                    () -> "attempt " + currentAttempt + " returned " + stale);
            assertTrue(stale.isCached());
            assertEquals("fresh-value:product", stale.getData(),
                    "stale data must carry the last-known-good value");
            Thread.sleep(25);
        }

        // The breaker must OPEN while every response remains a stale 200.
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState(),
                "breaker did not open while serving stale data");
        DataResponse open = service.fetchData("product");
        assertEquals(CacheStatus.STALE, open.getCacheStatus(),
                "OPEN breaker with stale data must still serve a 200");
        assertEquals("fresh-value:product", open.getData());
    }

    /**
     * With no stale entry to fall back on, an OPEN breaker must surface as
     * CircuitOpenException (not a generic upstream failure) so the HTTP layer can add
     * Retry-After and tell the client exactly when a retry is worthwhile.
     */
    @Test
    void shouldSurfaceCircuitOpenWhenNoStaleDataExists() {
        ExternalApiClient failing = query -> {
            throw new RuntimeException("downstream is down");
        };
        Cache<String, String> cache = new LRUCache<>(10, 300);
        CircuitBreaker breaker = new CircuitBreaker(1, 60_000);
        DataService service = new DataService(cache, failing, breaker,
                CacheMetrics.noop(), 2_000);

        assertThrows(DataService.UpstreamUnavailableException.class,
                () -> service.fetchData("no-fallback"));
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
        assertThrows(DataService.CircuitOpenException.class,
                () -> service.fetchData("no-fallback"));
    }

    /**
     * Task 5.4: a hung upstream must not block waiters indefinitely. The coalesced future
     * times out after 300 ms even though the API sleeps 5 s, and with no stale data available
     * the caller receives UpstreamUnavailableException whose root cause is the TimeoutException.
     */
    @Test
    void shouldTimeOutHungUpstreamWithinCoalesceDeadline() {
        ExternalApiClient slowClient = query -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "too late";
        };

        Cache<String, String> cache = new LRUCache<>(10, 300);
        CircuitBreaker breaker = new CircuitBreaker(100, 60_000); // never trips here
        DataService service = new DataService(cache, slowClient, breaker,
                CacheMetrics.noop(), 300);

        long start = System.nanoTime();
        // Two concurrent callers share one doomed future — both must fail fast.
        Thread callerA = new Thread(() ->
                assertThrows(DataService.UpstreamUnavailableException.class,
                        () -> service.fetchData("hung")));
        Thread callerB = new Thread(() ->
                assertThrows(DataService.UpstreamUnavailableException.class,
                        () -> service.fetchData("hung")));
        callerA.start();
        callerB.start();

        await().atMost(Duration.ofSeconds(2)).until(() -> !callerA.isAlive() && !callerB.isAlive());
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMillis < 2_000,
                "waiters were blocked " + elapsedMillis + "ms — timeout did not fire");
        assertEquals(1, breaker.getConsecutiveFailures(),
                "coalesced callers must record exactly one timeout failure");

        // Root cause of the surfaced failure is the CompletableFuture timeout itself.
        var thrown = assertThrows(DataService.UpstreamUnavailableException.class,
                () -> service.fetchData("hung-again"));
        assertInstanceOf(TimeoutException.class, unwrapToTimeout(thrown));
        assertEquals(2, breaker.getConsecutiveFailures(),
                "a subsequent timeout must increment the breaker failure count");
    }

    private static Throwable unwrapToTimeout(Throwable t) {
        Throwable c = t;
        while (c != null) {
            if (c instanceof TimeoutException || (c instanceof CompletionException
                    && c.getCause() instanceof TimeoutException)) {
                return c instanceof TimeoutException ? c : c.getCause();
            }
            c = c.getCause();
        }
        return t;
    }
}
