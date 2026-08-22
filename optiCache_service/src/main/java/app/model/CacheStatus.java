package app.model;

/**
 * Why a response was served the way it was — the cache's "explanation" surfaced to clients
 * via the {@code X-Cache-Status} header and to Micrometer via tagged counters.
 *
 * <ul>
 *   <li>{@code HIT}      — fresh value served from cache.</li>
 *   <li>{@code MISS}     — no value existed; this request initiated the external fetch.</li>
 *   <li>{@code COALESCED}— another request was already fetching this key; we joined its
 *                          {@link java.util.concurrent.CompletableFuture} instead of calling
 *                          the API again (the stampede-protection win).</li>
 *   <li>{@code STALE}    — the upstream failed (or the circuit breaker is OPEN) but an
 *                          expired entry existed; stale-while-revalidate served it and
 *                          scheduled a background refresh.</li>
 * </ul>
 */
public enum CacheStatus {
    HIT,
    MISS,
    COALESCED,
    STALE
}
