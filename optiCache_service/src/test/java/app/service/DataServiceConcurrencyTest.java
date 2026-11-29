package app.service;

import app.cache.Cache;
import app.cache.LRUCache;
import app.client.ExternalApiClient;
import app.metrics.CacheMetrics;
import app.model.DataResponse;
import app.resilience.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stampede-protection tests (Task 1 + Task 5.1): under a thundering herd, the external API
 * must be called EXACTLY ONCE and every waiter must receive the identical result.
 */
class DataServiceConcurrencyTest {

    /**
     * 100 concurrent threads hit the same uncached key simultaneously (released together by a
     * latch so they genuinely collide). CompletableFuture coalescing must funnel them all
     * through ONE upstream call.
     */
    @Test
    void shouldCoalesce100ConcurrentRequestsIntoSingleExternalCall()
            throws InterruptedException, ExecutionException {
        AtomicInteger externalCalls = new AtomicInteger();
        ExternalApiClient client = query -> {
            externalCalls.incrementAndGet();
            try {
                Thread.sleep(100); // widen the race window so all 100 pile up mid-fetch
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "value:" + query;
        };

        Cache<String, String> cache = new LRUCache<>(10, 300);
        DataService service = new DataService(cache, client);

        int herdSize = 100;
        ExecutorService executor = Executors.newFixedThreadPool(herdSize);
        CountDownLatch startGate = new CountDownLatch(1);

        List<Callable<DataResponse>> tasks = new ArrayList<>();
        for (int i = 0; i < herdSize; i++) {
            // Vary casing/whitespace — normalization maps every variant onto the same key.
            String variant = (i % 2 == 0) ? "ConCuRrEnCy" : "  CONCURRENCY  ";
            tasks.add(() -> {
                startGate.await();
                return service.fetchData(variant);
            });
        }

        List<Future<DataResponse>> futures = new ArrayList<>();
        for (Callable<DataResponse> task : tasks) {
            futures.add(executor.submit(task));
        }
        startGate.countDown(); // release the herd at once

        executor.shutdown();
        assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS), "herd did not finish");

        for (Future<DataResponse> future : futures) {
            assertEquals("value:concurrency", future.get().getData());
        }

        // THE assertion of this whole project: exactly one external call.
        assertEquals(1, externalCalls.get(),
                "stampede protection failed: upstream called " + externalCalls.get() + " times");
    }

    /**
     * Different keys must NOT be coalesced with each other — each gets its own single-flight
     * future, but repeated concurrent requests for the same key still collapse into one call.
     */
    @Test
    void shouldCoalescePerKeyNotGlobally() throws InterruptedException, ExecutionException {
        AtomicInteger externalCalls = new AtomicInteger();
        ExternalApiClient client = query -> {
            externalCalls.incrementAndGet();
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "value:" + query;
        };

        Cache<String, String> cache = new LRUCache<>(10, 300);
        CacheMetrics metrics = new CacheMetrics(new SimpleMeterRegistry());
        DataService service = new DataService(cache, client,
                new CircuitBreaker(3, 5_000), metrics, 2_000);

        ExecutorService executor = Executors.newFixedThreadPool(6);
        CountDownLatch gate = new CountDownLatch(1);
        List<Callable<DataResponse>> tasks = List.of(
                tagged(gate, service, "alpha"),
                tagged(gate, service, "ALPHA "),
                tagged(gate, service, "beta"),
                tagged(gate, service, "BETA"),
                tagged(gate, service, "alpha"),
                tagged(gate, service, "beta"));

        // Submit all six, then release them together so the same-key requests truly collide.
        List<Future<DataResponse>> futures = new ArrayList<>();
        for (Callable<DataResponse> task : tasks) {
            futures.add(executor.submit(task));
        }
        gate.countDown();
        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));

        for (Future<DataResponse> f : futures) {
            f.get();
        }
        // Two keys → exactly two external calls despite six concurrent requests.
        assertEquals(2, externalCalls.get());
        // Every request beyond the first per key was coalesced onto its sibling's future.
        java.util.function.Function<String, Double> count = tag -> {
            try {
                return metrics.requestCount(tag);
            } catch (Exception e) {
                return -1.0;
            }
        };
        assertTrue(count.apply("coalesced") >= 4,
                () -> "expected most requests to coalesce; meters: coalesced="
                        + count.apply("coalesced") + " miss=" + count.apply("miss")
                        + " hit=" + count.apply("hit"));
    }

    /**
     * The service-owned executor must cap concurrent external calls at the configured permit
     * count, even when unrelated keys would otherwise be fetched in parallel.
     */
    @Test
    void shouldBoundConcurrentUpstreamCallsToConfiguredConcurrency() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ExternalApiClient client = query -> {
            int running = active.incrementAndGet();
            maxActive.accumulateAndGet(running, Math::max);
            try {
                if (firstStarted.getCount() > 0) {
                    firstStarted.countDown();
                    try {
                        releaseFirst.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("bounded upstream call interrupted", e);
                    }
                }
                return "value:" + query;
            } finally {
                active.decrementAndGet();
            }
        };

        Cache<String, String> cache = new LRUCache<>(10, 300);
        DataService service = new DataService(cache, client,
                new CircuitBreaker(3, 5_000), CacheMetrics.noop(), 5_000, 1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            Future<DataResponse> alpha = executor.submit(() -> {
                gate.await();
                return service.fetchData("alpha");
            });
            Future<DataResponse> beta = executor.submit(() -> {
                gate.await();
                return service.fetchData("beta");
            });
            gate.countDown();

            assertTrue(firstStarted.await(2, TimeUnit.SECONDS), "first upstream call did not start");
            Thread.sleep(100);
            assertEquals(1, maxActive.get(),
                    "more than one upstream call ran with a one-permit executor");

            releaseFirst.countDown();
            assertEquals("value:alpha", alpha.get(5, TimeUnit.SECONDS).getData());
            assertEquals("value:beta", beta.get(5, TimeUnit.SECONDS).getData());
            assertEquals(1, maxActive.get(), "the semaphore must remain the concurrency ceiling");
            assertEquals(0, active.get(), "upstream worker count must return to zero");
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
            service.shutdownExecutors();
        }
    }

    private Callable<DataResponse> tagged(CountDownLatch gate, DataService service, String q) {
        return () -> {
            gate.await();
            return service.fetchData(q);
        };
    }
}
