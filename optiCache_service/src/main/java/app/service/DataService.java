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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
 * fetch lands. A caller that instead finds a background revalidation returns its stale value
 * immediately without competing for a foreground attempt. The upstream API is invoked exactly
 * once no matter how large the herd.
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
 * {@link CacheStatus#STALE}. Exactly one shared background refresh is installed through the same
 * {@code inFlight} map, so a hundred concurrent stale callers produce one upstream attempt, not
 * a second stampede. That refresh runs on the dedicated bounded executor below; the NEXT request
 * finds fresh data. Users see slightly-old data instead of a 500 — almost always the right trade
 * for read-heavy workloads (this is what Cloudflare/Vercel CDNs do at the edge).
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
     * Key -> single-flight loader. The magic of coalescing lives here: at most ONE attempt per
     * key exists at any moment. Foreground misses and stale-while-revalidate refreshes both
     * use this map; the {@link InFlightLoad#background()} flag lets a foreground request
     * recognise a background refresh and serve stale data immediately instead of joining it.
     */
    private final ConcurrentHashMap<String, InFlightLoad> inFlight = new ConcurrentHashMap<>();

    /**
     * Dedicated executor for every external API call, including stale-while-revalidate
     * refreshes. Virtual threads keep I/O-bound work off request carriers and away from
     * {@link java.util.concurrent.ForkJoinPool#commonPool()}, while the semaphore below bounds
     * how many calls may hit the downstream API concurrently.
     */
    private final ExecutorService upstreamExecutor;

    /** Concurrency gate for {@link #upstreamExecutor}; acquired by each submitted call. */
    private final Semaphore upstreamSlots;

    /** Number of upstream tasks currently running or waiting for a concurrency slot. */
    private final AtomicInteger activeUpstreamCount = new AtomicInteger();

    /** Test-friendly minimal wiring: sensible breaker/metrics defaults. */
    public DataService(Cache<String, String> queryCache, ExternalApiClient externalApiClient) {
        this(queryCache, externalApiClient,
                new CircuitBreaker(3, 5_000),
                CacheMetrics.noop(),
                2_000);
    }

    /** Production wiring with the default upstream concurrency limit. */
    public DataService(Cache<String, String> queryCache,
                       ExternalApiClient externalApiClient,
                       CircuitBreaker circuitBreaker,
                       CacheMetrics metrics,
                       long coalesceTimeoutMs) {
        this(queryCache, externalApiClient, circuitBreaker, metrics,
                coalesceTimeoutMs, 16);
    }

    /** Production wiring — explicit because several test-friendly constructors exist. */
    @Autowired
    public DataService(Cache<String, String> queryCache,
                       ExternalApiClient externalApiClient,
                       CircuitBreaker circuitBreaker,
                       CacheMetrics metrics,
                       @Value("${cache.coalesceTimeoutMs:2000}") long coalesceTimeoutMs,
                       @Value("${cache.upstreamMaxConcurrency:16}") int upstreamMaxConcurrency) {
        if (upstreamMaxConcurrency < 1) {
            throw new IllegalArgumentException(
                    "cache.upstreamMaxConcurrency must be at least 1");
        }
        this.queryCache = queryCache;
        this.externalApiClient = externalApiClient;
        this.circuitBreaker = circuitBreaker;
        this.metrics = metrics;
        this.coalesceTimeoutMs = coalesceTimeoutMs;
        this.upstreamSlots = new Semaphore(upstreamMaxConcurrency);
        this.upstreamExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("upstream-", 0).factory());
        metrics.registerCircuitBreakerGauge(circuitBreaker);
        metrics.registerInFlightGauge(inFlight);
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
        InFlightLoad load = inFlight.computeIfAbsent(key, k -> {
            createdHere.set(Boolean.TRUE);
            return new InFlightLoad(startUpstream(k), false);
        });
        boolean initiator = createdHere.get();
        createdHere.remove(); // we may run on pooled threads — never leak the flag

        // A background refresh is deliberately NOT a foreground wait: the entry is already
        // stale, so this caller gets the last-known value immediately while the one shared
        // refresh continues. If the refresh has already repopulated the cache, prefer it.
        if (!initiator && load.background()) {
            String refreshed = queryCache.get(key);
            if (refreshed != null) {
                metrics.incrementRequest("hit");
                return new DataResponse(query, refreshed, true, currentEpochSeconds(),
                        CacheStatus.HIT);
            }
            String staleValue = queryCache.getStale(key);
            if (staleValue != null) {
                LOGGER.debug("Serving STALE data for key '{}' while background refresh runs", key);
                return staleResponse(query, staleValue, CacheMetrics.SWR_DEDUPLICATED_RESULT);
            }
            // No stale value to serve (e.g. the entry was invalidated): join the refresh.
        }

        if (initiator) {
            metrics.incrementRequest("miss");
        } else {
            metrics.incrementRequest("coalesced");
        }

        CompletableFuture<String> future = load.future();
        try {
            // All herd members block here on the SAME future; only one upstream call runs.
            String fetched = future.join();
            queryCache.put(key, fetched);
            return new DataResponse(query, fetched, false, currentEpochSeconds(),
                    initiator ? CacheStatus.MISS : CacheStatus.COALESCED);
        } catch (CompletionException e) {
            // Leave the failed load in the map until the refresh transaction replaces it. If we
            // removed it first, a concurrent caller could start a fresh foreground attempt in
            // the gap and turn the intended single background refresh into a second wait.
            LOGGER.debug("External fetch failed for key '{}': {}", key, rootMessage(e));
            return serveStaleWhileRevalidating(key, query, e, load, initiator);
        } finally {
            // Only the initiator owns cleanup for a foreground attempt. Letting every joiner
            // remove the failed future would open a gap where a new foreground attempt could
            // start before the SWR refresh is installed. Background refreshes remove
            // themselves in their completion callback.
            if (initiator && !load.background()) {
                inFlight.remove(key, load);
            }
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
        Future<?> upstreamTask;
        try {
            upstreamTask = submitUpstream(key, bounded);
        } catch (RejectedExecutionException rejected) {
            // The executor only rejects after shutdown; fail this attempt instead of leaving
            // callers parked on a future that will never be started.
            return CompletableFuture.failedFuture(rejected);
        }
        bounded.orTimeout(coalesceTimeoutMs, TimeUnit.MILLISECONDS);

        // Returning the whenComplete stage means callers do not observe the outcome until the
        // breaker transition is visible. It also runs exactly once per admitted attempt.
        return bounded.whenComplete(
                (value, failure) -> recordOutcome(key, upstreamTask, failure));
    }

    /**
     * Submits one cancellable task to the dedicated upstream executor. The semaphore bounds
     * concurrent I/O without creating a platform-thread pool; queued virtual threads remain
     * cheap and can still be interrupted by a timeout while waiting for a slot.
     */
    private Future<?> submitUpstream(String key, CompletableFuture<String> bounded) {
        return upstreamExecutor.submit(() -> {
            activeUpstreamCount.incrementAndGet();
            boolean acquired = false;
            try {
                upstreamSlots.acquire();
                acquired = true;
                try {
                    bounded.complete(callExternal(key));
                } catch (Throwable failure) {
                    bounded.completeExceptionally(failure);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                bounded.completeExceptionally(interrupted);
            } finally {
                if (acquired) {
                    upstreamSlots.release();
                }
                activeUpstreamCount.decrementAndGet();
            }
        });
    }

    private void recordOutcome(String key, Future<?> upstreamTask, Throwable failure) {
        if (failure == null) {
            circuitBreaker.onSuccess();
            return;
        }

        if (rootCause(failure) instanceof TimeoutException) {
            metrics.recordUpstreamTimeout();
            boolean cancelled = upstreamTask.cancel(true);
            metrics.recordUpstreamCancellation(cancelled);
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
     * Stale-while-revalidate: return expired-but-present data immediately and let the initiator
     * of the failed foreground attempt install one shared background refresh for the next caller.
     * Joiners only read stale data; they never schedule competing refreshes.
     */
    private DataResponse serveStaleWhileRevalidating(String key, String originalQuery,
                                                     Throwable upstreamFailure,
                                                     InFlightLoad failedLoad,
                                                     boolean initiator) {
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
        LOGGER.debug("Serving STALE data for key '{}' while revalidating", key);
        // Only the initiator may replace its failed load. Joiners serve stale immediately and
        // leave the map untouched; this closes the gap where a removed failed future could let
        // a new foreground attempt become the unintended "background" refresh.
        if (initiator) {
            scheduleBackgroundRefresh(key, failedLoad);
        }
        return staleResponse(originalQuery, stale, "stale");
    }

    private DataResponse staleResponse(String originalQuery, String stale, String resultTag) {
        metrics.incrementRequest(resultTag);
        return new DataResponse(originalQuery, stale, true, currentEpochSeconds(),
                CacheStatus.STALE);
    }

    /**
     * Dispatches the one fire-and-forget refresh owned by this failed foreground attempt.
     *
     * <p>The refresh atomically replaces the failed load in {@link #inFlight}, so a concurrent
     * caller cannot slip a new foreground attempt into the gap and turn the refresh into a
     * second waiter. Every concurrent stale caller observes the same background attempt and
     * returns its stale value immediately; only the initiator arrives here. The owning callback
     * removes the entry when the refresh finishes, allowing a later request wave to retry.</p>
     */
    private void scheduleBackgroundRefresh(String key, InFlightLoad failedLoad) {
        AtomicBoolean installed = new AtomicBoolean(false);
        final InFlightLoad refreshLoad;
        try {
            refreshLoad = inFlight.compute(key, (k, current) -> {
                if (current == failedLoad) {
                    installed.set(true);
                    return new InFlightLoad(startUpstream(k), true);
                }
                // A newer foreground attempt claimed the key; it owns the next refresh.
                return current;
            });
        } catch (RuntimeException schedulingFailure) {
            LOGGER.info("Background refresh could not be scheduled for key '{}': {}",
                    key, rootMessage(schedulingFailure));
            return;
        }

        if (!installed.get()) {
            return;
        }

        refreshLoad.future().whenComplete((value, failure) -> {
            try {
                if (failure == null) {
                    if (value != null) {
                        queryCache.put(key, value);
                        LOGGER.debug("Background refresh completed for key '{}'", key);
                    }
                } else {
                    LOGGER.info("Background refresh failed for key '{}': {}",
                            key, rootMessage(failure));
                }
            } catch (RuntimeException cacheFailure) {
                // The user already received stale data; a cache write failure must not escape
                // from a completion callback.
                LOGGER.warn("Background refresh result could not be cached for key '{}'",
                        key, cacheFailure);
            } finally {
                inFlight.remove(key, refreshLoad);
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

    /**
     * Gracefully drains the dedicated executor: stop accepting work, give in-flight calls a
     * short window to finish, then interrupt anything still running.
     */
    @PreDestroy
    void shutdownExecutors() {
        upstreamExecutor.shutdown();
        try {
            if (!upstreamExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                upstreamExecutor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            upstreamExecutor.shutdownNow();
        }
    }

    /** Visible for tests: confirms lifecycle shutdown, not common-pool fallback. */
    boolean isUpstreamExecutorShutdown() {
        return upstreamExecutor.isShutdown();
    }

    /** Visible for tests: running plus slot-waiting upstream tasks. */
    int getActiveUpstreamTaskCount() {
        return activeUpstreamCount.get();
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

    /**
     * One loaded value in the single-flight map.
     *
     * @param future      caller-visible result
     * @param background  true for a stale-while-revalidate refresh
     */
    private record InFlightLoad(CompletableFuture<String> future, boolean background) {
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
