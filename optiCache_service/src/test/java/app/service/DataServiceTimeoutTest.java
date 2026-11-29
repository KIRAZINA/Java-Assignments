package app.service;

import app.cache.Cache;
import app.cache.LRUCache;
import app.client.ExternalApiClient;
import app.metrics.CacheMetrics;
import app.resilience.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for the timeout path: a timed-out upstream attempt must be counted as
 * a breaker failure, its worker must be cancelled, and a late success must never reset the
 * breaker.
 */
class DataServiceTimeoutTest {

    @Test
    void timedOutRequestIsCountedAsFailureAndCancelsUpstream() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExternalApiClient client = query -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return "late-success";
        };

        CircuitBreaker breaker = new CircuitBreaker(3, 60_000);
        CacheMetrics metrics = new CacheMetrics(new SimpleMeterRegistry());
        DataService service = newService(client, breaker, 100, metrics);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                service.fetchData("timeout");
            } catch (Throwable t) {
                thrown.set(t);
            }
        }, "timeout-caller");

        caller.start();
        assertTrue(started.await(1, TimeUnit.SECONDS), "upstream never started");
        boolean wasInterrupted = interrupted.await(2, TimeUnit.SECONDS);
        release.countDown();
        caller.join(2_000);

        assertFalse(caller.isAlive(), "fetchData did not return after the timeout");
        assertInstanceOf(DataService.UpstreamUnavailableException.class, thrown.get());
        assertTrue(wasInterrupted, "timed-out upstream task was not cancelled/interrupted");
        assertEquals(1, breaker.getConsecutiveFailures(),
                "timeout must be registered exactly once as a breaker failure");
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
        assertEquals(1.0, metrics.upstreamTimeoutCount(), 0.001,
                "timed-out execution must be counted exactly once");
        assertEquals(1.0, metrics.upstreamCancellationCount("cancelled"), 0.001,
                "successful interruption must be distinguishable from a failed cancel");
        assertEquals(0.0, metrics.inFlightSize(), 0.001,
                "timed-out load must be removed from the in-flight gauge");
    }

    @Test
    void lateSuccessAfterTimeoutDoesNotResetFailureCount() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        ExternalApiClient client = query -> {
            started.countDown();
            try {
                Thread.sleep(350);
            } catch (InterruptedException ignored) {
                // Deliberately ignore the cancellation so a success arrives after the timeout.
            }
            completed.countDown();
            return "late-success";
        };

        CircuitBreaker breaker = new CircuitBreaker(3, 60_000);
        DataService service = newService(client, breaker, 100);

        assertThrows(DataService.UpstreamUnavailableException.class,
                () -> service.fetchData("late-success"));
        assertTrue(started.await(1, TimeUnit.SECONDS), "upstream never started");
        assertTrue(completed.await(2, TimeUnit.SECONDS), "late upstream never completed");

        assertEquals(1, breaker.getConsecutiveFailures(),
                "late success must not reset the timeout failure");
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState(),
                "late success must not perform an onSuccess transition");
    }

    @Test
    void consecutiveTimeoutsTripCircuitOpenAndLateSuccessesCannotCloseIt() throws Exception {
        CountDownLatch completed = new CountDownLatch(3);
        ExternalApiClient client = query -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                // Logical timeout already happened; return a late success on purpose.
            }
            completed.countDown();
            return "late-success";
        };

        CircuitBreaker breaker = new CircuitBreaker(3, 60_000);
        DataService service = newService(client, breaker, 60);

        for (int i = 0; i < 3; i++) {
            assertThrows(DataService.UpstreamUnavailableException.class,
                    () -> service.fetchData("repeated-timeout"));
        }
        assertTrue(completed.await(2, TimeUnit.SECONDS), "late upstreams never completed");

        assertEquals(CircuitBreaker.State.OPEN, breaker.getState(),
                "three consecutive timeouts must trip the breaker");
        assertFalse(breaker.allowRequest(), "OPEN circuit must fail fast");
        assertThrows(DataService.CircuitOpenException.class,
                () -> service.fetchData("repeated-timeout"));
    }

    @Test
    void lateSuccessAfterHalfOpenProbeTimeoutCannotCloseCircuit() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch completed = new CountDownLatch(2);
        ExternalApiClient client = query -> {
            int call = calls.incrementAndGet();
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                // Return a late success; the probe already failed.
            }
            completed.countDown();
            return "late-success-" + call;
        };

        CircuitBreaker breaker = new CircuitBreaker(1, 100);
        DataService service = newService(client, breaker, 50);

        // First timeout trips OPEN (threshold = 1).
        assertThrows(DataService.UpstreamUnavailableException.class,
                () -> service.fetchData("half-open"));
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());

        // Cooldown elapses; the next request becomes the single HALF_OPEN probe and times out.
        Thread.sleep(150);
        assertThrows(DataService.UpstreamUnavailableException.class,
                () -> service.fetchData("half-open"));

        assertTrue(completed.await(2, TimeUnit.SECONDS), "late upstreams never completed");
        assertEquals(2, calls.get(), "expected one initial call and one HALF_OPEN probe");
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState(),
                "late success from the timed-out probe must not close the circuit");
    }

    private static DataService newService(ExternalApiClient client, CircuitBreaker breaker,
                                          long timeoutMillis) {
        return newService(client, breaker, timeoutMillis, CacheMetrics.noop());
    }

    private static DataService newService(ExternalApiClient client, CircuitBreaker breaker,
                                          long timeoutMillis, CacheMetrics metrics) {
        Cache<String, String> cache = new LRUCache<>(10, 300);
        return new DataService(cache, client, breaker, metrics, timeoutMillis);
    }
}
