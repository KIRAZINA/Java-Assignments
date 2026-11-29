package app.service;

import app.cache.Cache;
import app.cache.LRUCache;
import app.client.ExternalApiClient;
import app.metrics.CacheMetrics;
import app.model.CacheStatus;
import app.model.DataResponse;
import app.resilience.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 2 Task 2.1: stale-while-revalidate must be single-flight, and background work must
 * run on the service-owned upstream executor rather than {@code ForkJoinPool.commonPool()}.
 */
class DataServiceSWRTest {

    @Test
    void shouldServeStaleTo100ConcurrentCallersWithExactlyOneBackgroundRefresh() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger backgroundCalls = new AtomicInteger();
        CountDownLatch refreshStarted = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);

        ExternalApiClient client = query -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                return "fresh-value:" + query;
            }
            if (call == 2) {
                throw new IllegalStateException("foreground attempt fails to trigger SWR");
            }
            backgroundCalls.incrementAndGet();
            refreshStarted.countDown();
            try {
                releaseRefresh.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("background refresh was interrupted", e);
            }
            return "refreshed-value:" + query;
        };

        Cache<String, String> cache = new LRUCache<>(10, 1);
        DataService service = new DataService(cache, client,
                new CircuitBreaker(10, 60_000), CacheMetrics.noop(), 10_000);

        ExecutorService callers = Executors.newFixedThreadPool(100);
        CountDownLatch startGate = new CountDownLatch(1);
        try {
            DataResponse warm = service.fetchData("product");
            assertEquals(CacheStatus.MISS, warm.getCacheStatus());
            Thread.sleep(1_100); // expire the write TTL while keeping the stale value

            List<Callable<DataResponse>> tasks = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                tasks.add(() -> {
                    startGate.await();
                    return service.fetchData("product");
                });
            }
            List<Future<DataResponse>> futures = new ArrayList<>();
            for (Callable<DataResponse> task : tasks) {
                futures.add(callers.submit(task));
            }
            startGate.countDown();

            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS),
                    "the one background refresh never started");

            for (Future<DataResponse> future : futures) {
                DataResponse response = future.get(10, TimeUnit.SECONDS);
                assertEquals(CacheStatus.STALE, response.getCacheStatus(),
                        "every caller must be served stale while the refresh runs");
                assertEquals("fresh-value:product", response.getData());
                assertTrue(response.isCached());
            }

            assertEquals(3, calls.get(),
                    "expected warm-up + one foreground attempt + one background refresh");
            assertEquals(1, backgroundCalls.get(),
                    "100 stale callers must dispatch exactly one background refresh");
            Thread.sleep(100);
            assertEquals(1, backgroundCalls.get(),
                    "no additional background refresh may start while the first is still running");
        } finally {
            releaseRefresh.countDown();
            callers.shutdownNow();
            callers.awaitTermination(5, TimeUnit.SECONDS);
            service.shutdownExecutors();
        }

        await().atMost(Duration.ofSeconds(5)).until(() ->
                "refreshed-value:product".equals(cache.get("product")));
    }

    @Test
    void backgroundSwrReuseIsTaggedSeparatelyFromForegroundCoalescing() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch refreshStarted = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);

        ExternalApiClient client = query -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                return "fresh-value:" + query;
            }
            if (call == 2) {
                throw new IllegalStateException("foreground attempt fails to trigger SWR");
            }
            refreshStarted.countDown();
            try {
                releaseRefresh.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("background refresh was interrupted", e);
            }
            return "refreshed-value:" + query;
        };

        LRUCache<String, String> cache = new LRUCache<>(10, 1);
        CacheMetrics metrics = new CacheMetrics(new SimpleMeterRegistry());
        DataService service = new DataService(cache, client,
                new CircuitBreaker(10, 60_000), metrics, 10_000);
        try {
            service.fetchData("product");
            Thread.sleep(1_100);

            DataResponse trigger = service.fetchData("product");
            assertEquals(CacheStatus.STALE, trigger.getCacheStatus());
            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS),
                    "background refresh did not start");
            assertEquals(1.0, metrics.inFlightSize(), 0.001,
                    "gauge must reflect the live background refresh");

            // This caller arrives after the background load is installed: it is an SWR
            // dedupe, not a foreground waiter sharing an in-flight fetch.
            DataResponse deduped = service.fetchData("product");
            assertEquals(CacheStatus.STALE, deduped.getCacheStatus());
            assertEquals("fresh-value:product", deduped.getData());
            assertEquals(0.0, metrics.requestCount("coalesced"), 0.001);
            assertEquals(1.0, metrics.requestCount("stale"), 0.001);
            assertEquals(1.0, metrics.requestCount(CacheMetrics.SWR_DEDUPLICATED_RESULT), 0.001);
        } finally {
            releaseRefresh.countDown();
            service.shutdownExecutors();
        }
        await().atMost(Duration.ofSeconds(5)).until(() ->
                "refreshed-value:product".equals(cache.get("product")));
    }

    @Test
    void staleValueOlderThanMaxStaleTtlIsNotServed() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ExternalApiClient client = query -> {
            if (calls.incrementAndGet() == 1) {
                return "fresh-value:" + query;
            }
            throw new IllegalStateException("upstream still down");
        };

        LRUCache<String, String> cache = new LRUCache<>(10, 1,
                LRUCache.ExpirationPolicy.WRITE, 1);
        DataService service = new DataService(cache, client,
                new CircuitBreaker(10, 60_000), CacheMetrics.noop(), 1_000);
        try {
            service.fetchData("long-outage");
            Thread.sleep(2_200); // older than ttl(1s) + maxStaleTtl(1s)

            assertThrows(DataService.UpstreamUnavailableException.class,
                    () -> service.fetchData("long-outage"),
                    "data beyond the stale-retention window must surface as 503-worthy failure");
            assertNull(cache.getStale("long-outage"),
                    "the over-age corpse must be evicted, not resurrected");
            assertEquals(1, cache.getStats().getEvictions());
        } finally {
            service.shutdownExecutors();
        }
    }

    @Test
    void shouldRunRefreshOnDedicatedExecutorAndDrainWithoutWorkerLeaks() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch refreshStarted = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);
        AtomicReference<String> refreshThreadName = new AtomicReference<>();

        ExternalApiClient client = query -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                return "fresh-value:" + query;
            }
            if (call == 2) {
                throw new IllegalStateException("foreground attempt fails to trigger SWR");
            }
            refreshStarted.countDown();
            refreshThreadName.set(Thread.currentThread().getName());
            try {
                releaseRefresh.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("background refresh was interrupted", e);
            }
            return "refreshed-value:" + query;
        };

        Cache<String, String> cache = new LRUCache<>(10, 1);
        DataService service = new DataService(cache, client,
                new CircuitBreaker(10, 60_000), CacheMetrics.noop(), 10_000);
        try {
            service.fetchData("product");
            Thread.sleep(1_100);

            DataResponse stale = service.fetchData("product");
            assertEquals(CacheStatus.STALE, stale.getCacheStatus());
            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS),
                    "background refresh did not start");

            await().atMost(Duration.ofSeconds(2)).until(() ->
                    service.getActiveUpstreamTaskCount() == 1);
            assertNotNull(refreshThreadName.get());
            assertTrue(refreshThreadName.get().startsWith("upstream-"),
                    () -> "refresh ran on an unexpected thread: " + refreshThreadName.get());
            assertFalse(refreshThreadName.get().startsWith("ForkJoinPool"),
                    "background refresh must not use the common pool");

            releaseRefresh.countDown();
            await().atMost(Duration.ofSeconds(5)).until(() ->
                    "refreshed-value:product".equals(cache.get("product")));
            await().atMost(Duration.ofSeconds(5)).until(() ->
                    service.getActiveUpstreamTaskCount() == 0);

            service.shutdownExecutors();
            assertTrue(service.isUpstreamExecutorShutdown(),
                    "dedicated executor must be shut down during lifecycle cleanup");
        } finally {
            releaseRefresh.countDown();
            service.shutdownExecutors();
        }
    }
}