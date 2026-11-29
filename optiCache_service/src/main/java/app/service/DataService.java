package app.service;

import app.cache.Cache;
import app.cache.CacheStats;
import app.client.ExternalApiClient;
import app.metrics.CacheMetrics;
import app.model.CacheStatus;
import app.model.DataResponse;
import app.resilience.CircuitBreaker;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Cache-first data service implementing three production patterns from scratch.
 *
 * <h2>1. Request coalescing via CompletableFuture (Task 1)</h2>
 * <p>The naive approach to stampede protection is a per-key {@code synchronized} block or
 * {@link java.util.concurrent.locks.ReentrantLock}: 999 of 1,000 concurrent callers BLOCK their
 * carrier threads doing nothing. With platform threads that burns ~1KB stack each and can
 * exhaust the pool; with virtual threads it pins nothing but still serializes needlessly.</p>
 *
 * <p>{@link CompletableFuture} inverts the model: the FIRST miss installs a future in
 * {@code inFlight} and starts exactly one upstream call. Every other caller's
 * {@code computeIfAbsent} returns the SAME future and simply {@code join()}s it — they park as
 * lightweight waiters, consume no lock, and are all completed simultaneously when the single
 * fetch lands. The upstream API is invoked exactly once no matter how large the herd.
 * {@link CompletableFuture#orTimeout(long, TimeUnit)} guarantees a hung upstream cannot hold
 * waiters forever: after the deadline the future completes exceptionally for everyone,
 * freeing them to fall back to stale data or error out. The timeout is also recorded as one
 * breaker failure, and the underlying upstream task is cancelled so the worker does not keep
 * consuming a thread for a result nobody can use. Breaker outcomes are recorded only from
 * the timed future, which makes a late-arriving success from a cancelled attempt harmless.</p>
 *
 * <h2>2. Circuit breaker (Task 3)</h2>
 * <p>Every admitted upstream call is wrapped by {@link CircuitBreaker}. After
 * {@code failureThreshold} consecutive failures the breaker OPENs and subsequent misses fail
 * fast without touching the network — protecting both our thread pools and the struggling
 * downstream (which often needs exactly that breathing room to recover).</p>
 *
 * <h2>3. Stale-while-revalidate (Task 3)</h2>
 * <p>When an external call fails OR the breaker is OPEN, we serve the last-known value from the
 * cache even though it is past its TTL ({@link Cache#getStale(Object)}) and mark the response
 * {@link CacheStatus#STALE}. A virtual thread then refreshes the entry in the background so the
 * NEXT request finds fresh data. Users see slightly-old data instead of a 500 — almost always
 * the right trade for read-heavy workloads (this is what Cloudflare/Vercel CDNs do at the edge).
 * When no stale value exists, the failure is surfaced as {@link UpstreamUnavailableException}
 * (or {@link CircuitOpenException} when the breaker is OPEN) for the HTTP layer to map to 503.</p>
 */
@Service
public class DataService {

    private static final Logger LOGGER = LoggerFactory.getLogger(DataService.class);

    private final Cache<String, String> queryCache;
    private final ExternalApiClient externalApiClient;
    private final CircuitBreaker circuitBreaker;
    private final CacheMetrics metrics;
    /** Coalesce timeout applied to every in-flight upstream load. */
    private final long coalesceTimeoutMs;

    /**
     * Key -> single-flight loader. The magic of coalescing lives here: at most ONE future per
     * key exists at any moment, and all concurrent requesters share it.
     */
    private final ConcurrentHashMap<String, CompletableFuture<String>> inFlight =
            new ConcurrentHashMap<>();

    /**
     * Background refresh pool for stale-while-revalidate. Virtual threads (Java 21) are ideal:
     * refreshes are I/O-bound, usually rare (only during upstream incidents), and must never
     * contend with request-serving platform threads.
     */
    private final ExecutorService refreshExecutor =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("swr-refresh-", 0).factory());

    /**
     * Upstream calls get their own cancellable task handle. {@link CompletableFuture#orTimeout}
     * completes the same future it is called on, so the future itself cannot be cancelled after
     * a timeout; this executor's {@link Future} is the handle that can interrupt the worker.
     */
    private final ExecutorService upstreamExecutor =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("upstream-", 0).factory());

    /** Test-friendly minimal wiring: sensible breaker/metrics defaults. */
    public DataService(Cache<String, String> queryCache, ExternalApiClient externalApiClient) {
        this(queryCache, externalApiClient,
                new CircuitBreaker(3, 5_000),
                CacheMetrics.noop(),
                2_000);
    }

    /** Production wiring — explicit because a second constructor exists. */
    @org.springframework.beans.factory.annotation.Autowired
    public DataService(Cache<String, String> queryCache,
                       ExternalApiClient externalApiClient,
                       CircuitBreaker circuitBreaker,
                       CacheMetrics metrics,
                       @org.springframework.beans.factory.annotation.Value(
                               "${cache.coalesceTimeoutMs:2000}") long coalesceTimeoutMs) {
        this.queryCache = queryCache;
        this.externalApiClient = externalApiClient;
        this.circuitBreaker = circuitBreaker;
        this.metrics = metrics;
        this.coalesceTimeoutMs = coalesceTimeoutMs;
        metrics.registerCircuitBreakerGauge(circuitBreaker);
    }

    public DataResponse fetchData(String query) {
        String key = normalize(query);

        // ---- Fast path: fresh value? -------------------------------------------------------
        String cachedValue = queryCache.get(key);
        if (cachedValue != null) {
            metrics.incrementRequest("hit");
            return new DataResponse(query, cachedValue, true, currentEpochSeconds(),
                    CacheStatus.HIT);
        }

        // ---- Miss path: coalesce through a single shared future ----------------------------
        // computeIfAbsent executes its mapping function synchronously IN the invoking thread
        // and at most once per insertion, so a ThreadLocal flag tells us with certainty
        // whether THIS caller created the loader (initiator) or found an existing one
        // (coalesced joiner). A naive containsKey() pre-check races and mis-tags joiners
        // that arrive between the check and the insert.
        ThreadLocal<Boolean> createdHere = ThreadLocal.withInitial(() -> Boolean.FALSE);
        CompletableFuture<String> future = inFlight.computeIfAbsent(key, k -> {
            createdHere.set(Boolean.TRUE);
            return startUpstream(k);
        });
        boolean initiator = createdHere.get();
        createdHere.remove(); // we may run on pooled threads — never leak the flag

        if (initiator) {
            metrics.incrementRequest("miss");
        } else {
            metrics.incrementRequest("coalesced");
        }

        try {
            // All herd members block here on the SAME future; only one upstream call runs.
            String fetched = future.join();
            queryCache.put(key, fetched);
            return new DataResponse(query, fetched, false, currentEpochSeconds(),
                    initiator ? CacheStatus.MISS : CacheStatus.COALESCED);
        } catch (CompletionException e) {
            // Upstream failed or hit the coalesce timeout → graceful degradation below.
            LOGGER.debug("External fetch failed for key '{}': {}", key, rootMessage(e));
            return serveStaleWhileRevalidating(key, query, e);
        } finally {
            // Remove only if it is still OUR future: a newer generation (post-failure retry)
            // may already have been installed by another waiting thread.
            inFlight.remove(key, future);
        }
    }

    /**
     * Admits, bounds, and observes one upstream attempt.
     *
     * <p>The breaker gate runs before the asynchronous task is submitted, so an OPEN circuit
     * never consumes a worker. The returned future is the <em>only</em> place where the
     * breaker is updated: it completes with the caller-visible outcome after the timeout
     * wrapper, and its completion callback is what records success/failure. The underlying
     * task is deliberately not allowed to touch the breaker, because after a timeout it may
     * still finish successfully; that late value must not reset the breaker or close an
     * OPEN/HALF_OPEN circuit.</p>
     */
    private CompletableFuture<String> startUpstream(String key) {
        if (!circuitBreaker.allowRequest()) {
            return CompletableFuture.failedFuture(new CircuitOpenException(
                    "Circuit breaker is OPEN for downstream API — failing fast for key " + key));
        }

        CompletableFuture<String> bounded = new CompletableFuture<>();
        Future<?> upstreamTask = upstreamExecutor.submit(() -> {
            try {
                bounded.complete(callExternal(key));
            } catch (Throwable failure) {
                bounded.completeExceptionally(failure);
            }
        });
        bounded.orTimeout(coalesceTimeoutMs, TimeUnit.MILLISECONDS);

        // Returning the whenComplete stage means callers do not observe the outcome until the
        // breaker transition is visible. It also runs exactly once per admitted attempt.
        return bounded.whenComplete(
                (value, failure) -> recordOutcome(key, upstreamTask, failure));
    }

    private void recordOutcome(String key, Future<?> upstreamTask, Throwable failure) {
        if (failure == null) {
            circuitBreaker.onSuccess();
            return;
        }

        if (rootCause(failure) instanceof TimeoutException) {
            boolean cancelled = upstreamTask.cancel(true);
            LOGGER.warn("Upstream timed out for key '{}' after {} ms; cancelled in-flight task: {}",
                    key, coalesceTimeoutMs, cancelled);
        }
        circuitBreaker.onFailure();
    }

    /** Raw synchronous client invocation with latency observation; no breaker bookkeeping. */
    private String callExternal(String key) {
        Timer.Sample sample = metrics.startExternalCall();
        try {
            return externalApiClient.fetchData(key);
        } finally {
            metrics.recordExternalCall(sample);
        }
    }

    /**
     * Stale-while-revalidate: return expired-but-present data immediately, kick off a virtual-
     * thread background refresh for the next caller.
     */
    private DataResponse serveStaleWhileRevalidating(String key, String originalQuery,
                                                     Throwable upstreamFailure) {
        String stale = queryCache.getStale(key);
        if (stale == null) {
            // Preserve the breaker's fail-fast signal: the controller maps it to 503 with a
            // Retry-After header, which is more useful than collapsing it into a generic
            // upstream outage. Other failures remain UpstreamUnavailableException.
            Throwable cause = rootCause(upstreamFailure);
            if (cause instanceof CircuitOpenException circuitOpen) {
                throw circuitOpen;
            }
            // Nothing to fall back on: surface the failure (with its root cause) to the caller.
            throw new UpstreamUnavailableException(
                    "Upstream unavailable and no cached value exists for '" + originalQuery + "'",
                    cause);
        }
        metrics.incrementRequest("stale");
        LOGGER.debug("Serving STALE data for key '{}' while revalidating", key);
        scheduleBackgroundRefresh(key);
        return new DataResponse(originalQuery, stale, true, currentEpochSeconds(),
                CacheStatus.STALE);
    }

    /**
     * Fire-and-forget refresh on a virtual thread. Errors are logged and swallowed — the point
     * of SWR is that the USER was already answered; a failed refresh simply leaves the stale
     * entry in place for the next attempt.
     */
    private void scheduleBackgroundRefresh(String key) {
        refreshExecutor.submit(() -> {
            try {
                String refreshed = startUpstream(key).join();
                queryCache.put(key, refreshed);
                LOGGER.debug("Background refresh completed for key '{}'", key);
            } catch (Exception e) {
                LOGGER.info("Background refresh failed for key '{}': {}", key, rootMessage(e));
            }
        });
    }

    public CacheStats getCacheStats() {
        return queryCache.getStats();
    }

    public CircuitBreaker getCircuitBreaker() {
        return circuitBreaker;
    }

    public void invalidate(String key) {
        if (key == null) {
            return;
        }
        queryCache.invalidate(normalize(key));
    }

    @PreDestroy
    void shutdownExecutors() {
        refreshExecutor.shutdownNow();
        upstreamExecutor.shutdownNow();
    }

    private String normalize(String query) {
        return query == null ? "" : query.trim().toLowerCase();
    }

    private long currentEpochSeconds() {
        return System.currentTimeMillis() / 1000;
    }

    private static String rootMessage(Throwable t) {
        Throwable cause = rootCause(t);
        return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** Thrown when the breaker is OPEN — the signal to consult stale data instead. */
    public static class CircuitOpenException extends RuntimeException {
        public CircuitOpenException(String message) {
            super(message);
        }
    }

    /** Thrown when upstream fails AND there is no stale fallback available. */
    public static class UpstreamUnavailableException extends RuntimeException {
        public UpstreamUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
