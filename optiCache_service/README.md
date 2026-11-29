# Cache-First API Aggregator

A Spring Boot 3.4 / Java 21 service that fetches data from an external API and caches
results in an in-memory LRU cache with TTL, stampede protection, stale-while-revalidate,
and a circuit breaker.

## Features

- LRU cache with configurable maximum size and write/access TTL
- Request coalescing: concurrent misses for the same key share one upstream call
- Dedicated bounded virtual-thread executor for upstream calls and background refreshes
- Stale-while-revalidate fallback with single-flight background refreshes
- Circuit breaker that fails fast after repeated upstream failures
- Timeout failures counted by the breaker, with cancellation of the underlying upstream task
- Cache metrics exposed through Actuator/Micrometer
- Central HTTP error contract for invalid input, upstream outages, and internal failures

## Structure

- `src/main/java/app/cache` — cache implementation and statistics
- `src/main/java/app/client` — external API client interface and mock implementation
- `src/main/java/app/config` — Spring configuration and properties
- `src/main/java/app/controller` — HTTP controller
- `src/main/java/app/exception` — global exception handler and immutable `ErrorResponse`
- `src/main/java/app/service` — cache coordination, coalescing, circuit breaker, and SWR

## Running

1. Build the project:
   ```bash
   mvn clean package
   ```
2. Run the application:
   ```bash
   mvn spring-boot:run
   ```

## API

| Method | Path | Description |
|---|---|---|
| `GET` | `/api/data?query=...` | Fetch a value; returns `X-Cache-Status`. |
| `GET` | `/api/cache/stats` | Cache hits, misses, hit rate, and evictions. |
| `DELETE` | `/api/cache?key=...` | Invalidate one cache entry. |
| `GET` | `/actuator/metrics` | Micrometer metrics (includes cache metrics). |

Successful responses keep the existing contract: HTTP `200` with the `DataResponse`
body and `X-Cache-Status: HIT | MISS | COALESCED | STALE`. A stale-while-revalidate
serve is still HTTP `200`; an upstream outage must not turn it into an error.

## Timeout and Cancellation Flow

Each admitted miss runs its upstream call on a cancellable virtual-thread task and wraps the
caller-visible future with `orTimeout(cache.coalesceTimeoutMs)`:

1. The circuit-breaker gate runs before the task is submitted, so an OPEN breaker consumes no
   worker.
2. If the upstream finishes first, the bounded future records one `onSuccess()`.
3. If the deadline wins, the bounded future records one `onFailure()`; the breaker sees the
   timeout as a failure even when the client never throws, and the underlying task is cancelled
   with `Future.cancel(true)`.
4. The timed future is the only path that updates the breaker. A client that ignores cancellation
   and eventually returns a successful value cannot call `onSuccess()`, so it cannot reset a
   failure count or close an OPEN/HALF_OPEN circuit.

Coalesced callers share the same bounded future, so a timed-out herd records one failure, not
one per waiter. Stale-while-revalidate background refreshes use the same bounded flow.

## Upstream Isolation and SWR Single-Flight

All external calls, including stale-while-revalidate refreshes, run on a service-owned
virtual-thread executor. It never uses `ForkJoinPool.commonPool()`, and a semaphore bounds
the number of simultaneously running upstream calls to `cache.upstreamMaxConcurrency`
(default `16`). Waiting virtual threads are cheap, while the permit count protects the
downstream API. `@PreDestroy` shuts the executor down gracefully, waits up to five seconds
for in-flight work, then interrupts anything still running.

A stale read never starts a second refresh. The initiator of the failed foreground attempt
atomically replaces its load in the shared `inFlight` map with one `background=true`
refresh. Every concurrent stale caller sees that entry and returns its last-known value
immediately; only the initiator may schedule. The refresh's completion callback owns its
removal, so the next request wave can retry cleanly. Consequently, 100 concurrent callers
against one expired key produce exactly one background upstream attempt and 100 stale
responses.

## Error Contract

All mapped errors use the same immutable JSON body:

```json
{
  "timestamp": "2026-11-29T19:20:38.123Z",
  "status": 503,
  "error": "Service Unavailable",
  "message": "Upstream service is temporarily unavailable and no cached data is available.",
  "path": "/api/data"
}
```

`timestamp` is an ISO-8601 instant, `status` is the HTTP status code, `error` is the
standard reason phrase, and `path` is the request URI. Messages are sanitized and never
contain stack traces, exception class names, or internal host details.

| Status | When | Extra header |
|---|---|---|
| `400 Bad Request` | Missing or blank `query`/`key`, failed parameter validation, or another client request error. | — |
| `503 Service Unavailable` | `UpstreamUnavailableException`: upstream failed and no stale value exists. | — |
| `503 Service Unavailable` | `CircuitOpenException`: the breaker rejected the call before the network request. | `Retry-After` in whole seconds, rounded up from `resilience.cooldownMs` (default `5`). |
| `500 Internal Server Error` | An unexpected exception escaped the controller/service path. | — |

Unexpected failures are logged server-side with their full cause, while the client
receives only `An unexpected internal error occurred.`

## Configuration

| Property | Default | Purpose |
|---|---|---|
| `cache.maxSize` | `100` | Maximum number of cached entries. |
| `cache.ttlSeconds` | `300` | Write TTL / hard age ceiling. |
| `cache.useAccessTtl` | `false` | Enables the dual write/access TTL policy. |
| `cache.accessTtlSeconds` | `60` | Idle TTL when `useAccessTtl` is enabled. |
| `cache.coalesceTimeoutMs` | `2000` | Maximum wait for one upstream fetch. |
| `cache.upstreamMaxConcurrency` | `16` | Maximum concurrent external API and background-refresh calls. |
| `resilience.failureThreshold` | `3` | Consecutive failures before the breaker opens. |
| `resilience.cooldownMs` | `5000` | Breaker open duration; also controls `Retry-After`. |
| `external-api.timeout-ms` | `150` | Mock upstream latency. |

## Testing

Run all tests with:

```bash
mvn clean test
```

**45 tests pass, with 0 failures, 0 errors, and 0 skipped.** The suite covers cache
behavior, coalescing, circuit-breaker transitions, stale-while-revalidate, Actuator
metrics, the existing `X-Cache-Status` contract, circuit-open propagation without stale
data, direct upstream timeout mapping, timeout failure registration, late-success rejection,
upstream cancellation, consecutive timeout transitions, and the global MockMvc error mappings
for 400/503/500 responses and the `Retry-After` header. Task 2.1 adds coverage for the
dedicated executor's concurrency ceiling and graceful shutdown, plus 100 concurrent stale
callers yielding exactly one background refresh and 100 immediate `STALE` responses.

## Notes

- The cache is thread-safe and supports concurrent access.
- `DataService` normalizes query keys by trimming whitespace and converting text to lowercase.
- Invalid configuration values for cache size or TTL throw `IllegalArgumentException`.
- The service is a single-node in-memory implementation; cache contents are not shared
  across application instances.
