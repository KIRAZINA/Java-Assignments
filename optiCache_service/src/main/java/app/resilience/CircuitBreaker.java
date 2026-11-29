package app.resilience;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A classic <strong>Circuit Breaker</strong> (Nygard / Release It!) implemented from scratch.
 *
 * <h2>The pattern</h2>
 * <p>In a microservice mesh, one slow downstream can drag down its callers via thread-pool
 * exhaustion, which cascades upward until the whole request path is dead — a "cascading failure".
 * The breaker breaks that chain by failing FAST once a downstream proves unhealthy:</p>
 *
 * <pre>
 *   CLOSED ──(failures >= threshold)──▶ OPEN ──(cooldown elapsed)──▶ HALF_OPEN
 *      ▲                                  │  (reject immediately)       │
 *      └──────── success ◀────── one probe succeeds ───────────────────┘
 *                                         one probe fails → back to OPEN
 * </pre>
 *
 * <ul>
 *   <li><b>CLOSED</b> — normal operation; every failure bumps the consecutive-failure count,
 *       every success resets it.</li>
 *   <li><b>OPEN</b> — {@link #allowRequest()} returns false instantly: no network call, no
 *       waiting threads. The caller serves stale cache data or an error immediately.</li>
 *   <li><b>HALF_OPEN</b> — after {@code cooldownMs} exactly ONE trial request is admitted; if it
 *       succeeds the circuit closes again, if it fails we snap straight back to OPEN without
 *       waiting for another full threshold.</li>
 * </ul>
 *
 * <p>Thread safety: state transitions happen inside synchronized blocks; counters are atomics.
 * The breaker never throws — resilience plumbing must itself be resilient.</p>
 */
public class CircuitBreaker {

    private static final Logger LOGGER = LoggerFactory.getLogger(CircuitBreaker.class);

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final int failureThreshold;
    private final long cooldownMillis;

    private final AtomicReference<State> state = new AtomicReference<>(State.CLOSED);
    /** Consecutive failures while CLOSED; reset on any success. */
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    /** Timestamp (millis) of the moment the circuit opened. */
    private final AtomicLong openedAtMillis = new AtomicLong();
    /** Guards HALF_OPEN so only ONE probe call is admitted per cooldown cycle. */
    private volatile boolean probeInFlight = false;

    public CircuitBreaker(int failureThreshold, long cooldownMillis) {
        if (failureThreshold <= 0) {
            throw new IllegalArgumentException("failureThreshold must be positive");
        }
        if (cooldownMillis <= 0) {
            throw new IllegalArgumentException("cooldownMillis must be positive");
        }
        this.failureThreshold = failureThreshold;
        this.cooldownMillis = cooldownMillis;
    }

    /**
     * Decides whether an external call may proceed right now. Must be paired with exactly one
     * follow-up {@link #onSuccess()} or {@link #onFailure()} for admitted calls.
     *
     * @return true to admit the call, false when the circuit is OPEN (fail fast)
     */
    public boolean allowRequest() {
        switch (state.get()) {
            case CLOSED:
                return true;
            case OPEN:
                long elapsed = System.currentTimeMillis() - openedAtMillis.get();
                if (elapsed >= cooldownMillis) {
                    // Cooldown over: try ONE probe. Transition under the lock so only a single
                    // thread flips us into HALF_OPEN and wins the probe slot.
                    synchronized (this) {
                        if (state.get() == State.OPEN) {
                            LOGGER.info("Circuit breaker [{} -> HALF_OPEN]: cooldown elapsed "
                                    + "({} ms), admitting one probe request", State.OPEN, elapsed);
                            state.set(State.HALF_OPEN);
                            probeInFlight = false;
                        } else {
                            return state.get() == State.HALF_OPEN && tryClaimProbe();
                        }
                    }
                    return tryClaimProbe();
                }
                return false; // still cooling down — fail fast, serve stale upstream of here
            case HALF_OPEN:
            default:
                return tryClaimProbe();
        }
    }

    /** Only one probe may run at a time in HALF_OPEN. */
    private boolean tryClaimProbe() {
        if (probeInFlight) {
            return false;
        }
        probeInFlight = true;
        return true;
    }

    /** Records a successful external call. */
    public void onSuccess() {
        probeInFlight = false;
        State previous = state.getAndSet(State.CLOSED);
        if (previous != State.CLOSED) {
            LOGGER.info("Circuit breaker [{} -> CLOSED]: probe succeeded, restoring normal calls",
                    previous);
        }
        consecutiveFailures.set(0);
    }

    /** Records a failed external call and trips the breaker at the threshold. */
    public void onFailure() {
        probeInFlight = false;
        State current = state.get();
        if (current == State.HALF_OPEN) {
            // The probe failed — do not give callers hope; reopen instantly.
            trip("HALF_OPEN");
            return;
        }
        int failures = consecutiveFailures.incrementAndGet();
        if (current == State.CLOSED && failures >= failureThreshold) {
            trip("CLOSED (" + failures + " consecutive failures)");
        }
    }

    private void trip(String from) {
        synchronized (this) {
            if (state.get() != State.OPEN) {
                openedAtMillis.set(System.currentTimeMillis());
                state.set(State.OPEN);
                consecutiveFailures.set(0);
                LOGGER.info("Circuit breaker [{} -> OPEN]: failing fast for {} ms",
                        from, cooldownMillis);
            }
        }
    }

    /** @return current state (for metrics gauge and tests). */
    public State getState() {
        return state.get();
    }

    /**
     * @return consecutive failures recorded while CLOSED; reset to zero on success or when
     *         the breaker trips OPEN (useful for diagnostics and timeout-regression tests)
     */
    public int getConsecutiveFailures() {
        return consecutiveFailures.get();
    }

    /** Gauge-friendly ordinal: 0=CLOSED, 1=OPEN, 2=HALF_OPEN. */
    public int getStateOrdinal() {
        return state.get().ordinal();
    }
}
