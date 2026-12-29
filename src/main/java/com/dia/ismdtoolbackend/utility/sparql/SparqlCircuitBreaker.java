package com.dia.ismdtoolbackend.utility.sparql;

import com.dia.ismdtoolbackend.exception.SparqlEndpointUnavailableException;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Lightweight per-endpoint circuit breaker for SPARQL calls.
 *
 * <p>Three states implicit in two fields ({@code consecutiveFailures}, {@code openedAt}):
 * <ul>
 *   <li><strong>Closed</strong> — calls flow through; failures increment a counter.</li>
 *   <li><strong>Open</strong> — after {@link #failureThreshold} consecutive failures,
 *       calls fail fast for {@link #cooldownMillis} so a thundering herd doesn't slam
 *       an already-dead endpoint.</li>
 *   <li><strong>Half-open</strong> (implicit) — once cooldown expires, exactly one trial call
 *       passes through; concurrent calls fail fast until it finishes. Success closes the
 *       breaker; failure re-opens it for another cooldown window.</li>
 * </ul>
 *
 * <p>{@link #probe} asks the endpoint in the background while the breaker is open. Run more often
 * than the cooldown, it keeps every caller failing fast until the endpoint answers; without it the
 * half-open trial above still recovers the breaker.
 *
 * <p>Only a {@link SparqlEndpointUnavailableException} accepted by {@code countsAsFailure} counts
 * as a failure. Other ones propagate without changing the state, and domain exceptions (e.g.
 * invalid IRI) propagate untouched.
 *
 * <p>Stateful, thread-safe, plain Java. Construct one per endpoint.
 */
@Slf4j
public final class SparqlCircuitBreaker {

    private final String endpointLabel;
    private final int failureThreshold;
    private final long cooldownMillis;
    private final Clock clock;
    private final Predicate<SparqlEndpointUnavailableException> countsAsFailure;

    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong openedAt = new AtomicLong(0);
    private final AtomicBoolean trialInFlight = new AtomicBoolean(false);

    public SparqlCircuitBreaker(String endpointLabel, int failureThreshold, long cooldownMillis) {
        this(endpointLabel, failureThreshold, cooldownMillis, e -> true);
    }

    public SparqlCircuitBreaker(String endpointLabel, int failureThreshold, long cooldownMillis,
                                Predicate<SparqlEndpointUnavailableException> countsAsFailure) {
        this(endpointLabel, failureThreshold, cooldownMillis, countsAsFailure, Clock.systemUTC());
    }

    /** {@code clock} must never read epoch millisecond 0, which marks the breaker closed. */
    SparqlCircuitBreaker(String endpointLabel, int failureThreshold, long cooldownMillis, Clock clock) {
        this(endpointLabel, failureThreshold, cooldownMillis, e -> true, clock);
    }

    SparqlCircuitBreaker(String endpointLabel, int failureThreshold, long cooldownMillis,
                         Predicate<SparqlEndpointUnavailableException> countsAsFailure, Clock clock) {
        this.endpointLabel = endpointLabel;
        this.failureThreshold = failureThreshold;
        this.cooldownMillis = cooldownMillis;
        this.countsAsFailure = countsAsFailure;
        this.clock = clock;
    }

    /**
     * Execute {@code action}, with circuit-breaker fast-fail when the endpoint
     * has been failing recently. Only {@link SparqlEndpointUnavailableException}
     * counts toward the failure threshold.
     */
    public <T> T call(Supplier<T> action) {
        long openSince = openedAt.get();
        if (openSince > 0) {
            long elapsed = clock.millis() - openSince;
            if (elapsed < cooldownMillis) {
                throw new SparqlEndpointUnavailableException(endpointLabel,
                        endpointLabel + " circuit breaker open (last failure " + elapsed + "ms ago)");
            }
            if (!trialInFlight.compareAndSet(false, true)) {
                throw new SparqlEndpointUnavailableException(endpointLabel,
                        endpointLabel + " circuit breaker half-open (trial call in progress)");
            }
            try {
                return attempt(action);
            } finally {
                trialInFlight.set(false);
            }
        }
        return attempt(action);
    }

    /**
     * Runs {@code check} only when the breaker has opened and not closed since. Success closes it;
     * a counted failure restarts the cooldown. Never throws the endpoint's own unavailability.
     */
    public void probe(Runnable check) {
        long openSince = openedAt.get();
        if (openSince == 0 || !trialInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            check.run();
            onSuccess();
        } catch (SparqlEndpointUnavailableException e) {
            // Not extended when a call closed or re-opened the breaker meanwhile.
            if (countsAsFailure.test(e)) {
                openedAt.compareAndSet(openSince, clock.millis());
            }
            log.debug("{} is still down: {}", endpointLabel, e.getMessage());
        } finally {
            trialInFlight.set(false);
        }
    }

    private <T> T attempt(Supplier<T> action) {
        try {
            T result = action.get();
            onSuccess();
            return result;
        } catch (SparqlEndpointUnavailableException e) {
            if (countsAsFailure.test(e)) {
                onFailure();
            }
            throw e;
        }
    }

    private void onSuccess() {
        if (openedAt.getAndSet(0) > 0) {
            log.info("{} circuit breaker closed after successful call.", endpointLabel);
        }
        consecutiveFailures.set(0);
    }

    private void onFailure() {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures < failureThreshold) {
            return;
        }
        long now = clock.millis();
        long prev = openedAt.getAndSet(now);
        if (prev == 0) {
            log.warn("{} circuit breaker opened after {} consecutive failures (cooldown {}ms).",
                    endpointLabel, failures, cooldownMillis);
        } else {
            log.warn("{} circuit breaker stays open (trial call failed; cooldown extended by {}ms).",
                    endpointLabel, cooldownMillis);
        }
    }

    // Visible for testing
    boolean isOpen() {
        long openSince = openedAt.get();
        if (openSince == 0) return false;
        return clock.millis() - openSince < cooldownMillis;
    }
}
