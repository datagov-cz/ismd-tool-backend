package com.dia.ismdtoolbackend.utility.sparql;

import com.dia.ismdtoolbackend.exception.SparqlEndpointUnavailableException;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.atlas.web.HttpException;
import org.apache.jena.query.QueryCancelledException;
import org.apache.jena.query.QueryExecution;
import org.apache.jena.query.ResultSet;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.sparql.engine.http.QueryExceptionHTTP;
import org.apache.jena.sparql.exec.http.QueryExecutionHTTPBuilder;

import javax.net.ssl.SSLException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Executes SPARQL queries against an external HTTP endpoint, applying:
 * <ul>
 *   <li>endpoint-empty pre-check that fails fast with the endpoint's
 *       {@link SparqlEndpointUnavailableException} so misconfiguration surfaces
 *       as a clear 503 instead of a downstream NPE,</li>
 *   <li>configured timeout on every call,</li>
 *   <li>uniform exception wrapping via {@link SparqlExceptionMapper#strict},</li>
 *   <li>an optional {@link SparqlCircuitBreaker} that fails calls fast while the endpoint is
 *       down, so an outage costs one timeout per cooldown instead of one per request.</li>
 * </ul>
 *
 * <p>Instantiated per-endpoint by each SPARQL client (Esbirka, RPP, NKD). Plain
 * Java class, not a Spring bean — clients inject their {@code @ConfigurationProperties}
 * and build their executor in the constructor. Two executors for the same
 * endpoint never need to coexist, so the per-bean shape would be ceremony.
 */
@Slf4j
public final class HttpSparqlExecutor {

    @Getter
    private final String endpointLabel;
    private final String endpointUrl;
    private final int timeoutMs;
    private final HttpClient httpClient;

    /**
     * Bounds concurrent in-flight queries to this endpoint, or {@code null} for no limit.
     *
     * <p>Without a bulkhead a slow endpoint lets every request thread pile onto it at once, each
     * holding its own connection for the full timeout. Permits are released in a {@code finally},
     * and a thread that cannot get one within the query timeout fails as endpoint-unavailable
     * rather than queueing without bound.
     */
    private final Semaphore concurrencyLimiter;

    /**
     * Fails calls fast while the endpoint is down, or {@code null} for none. Sits outside the
     * concurrency limit, so a call it rejects never waits for a permit.
     */
    private final SparqlCircuitBreaker breaker;

    /**
     * @param endpointLabel  short human-readable name (e.g. {@code "e-Sbírka"}).
     *                       Surfaced in exception messages and the global handler's
     *                       Czech response, so spell it the way you want a user to
     *                       see it.
     * @param endpointUrl    the SPARQL endpoint URL; may be blank/null at construction
     *                       time (Spring {@code @Value} default), in which case calls
     *                       fail fast with a clear "not configured" exception.
     * @param timeoutMs      per-query timeout in milliseconds.
     * @param httpClient     shared, pooled {@link HttpClient} (see
     *                       {@code ExternalSparqlConfig}). May be {@code null}, in which
     *                       case Jena falls back to a per-call client — kept nullable so
     *                       tests and any legacy caller construct without wiring a client.
     */
    public HttpSparqlExecutor(String endpointLabel, String endpointUrl, int timeoutMs,
                              HttpClient httpClient) {
        this(endpointLabel, endpointUrl, timeoutMs, httpClient, 0);
    }

    /**
     * @param maxConcurrentRequests upper bound on in-flight queries to this endpoint;
     *                              {@code <= 0} means unlimited.
     */
    public HttpSparqlExecutor(String endpointLabel, String endpointUrl, int timeoutMs,
                              HttpClient httpClient, int maxConcurrentRequests) {
        this(endpointLabel, endpointUrl, timeoutMs, httpClient, maxConcurrentRequests, null);
    }

    /**
     * @param breaker shared by every executor of this endpoint, so the outage state outlives one
     *                executor; {@code null} for none. Build it with {@link #outageBreaker}.
     */
    public HttpSparqlExecutor(String endpointLabel, String endpointUrl, int timeoutMs,
                              HttpClient httpClient, int maxConcurrentRequests,
                              SparqlCircuitBreaker breaker) {
        this.endpointLabel = endpointLabel;
        this.endpointUrl = endpointUrl;
        this.timeoutMs = timeoutMs;
        this.httpClient = httpClient;
        this.concurrencyLimiter = maxConcurrentRequests > 0
                ? new Semaphore(maxConcurrentRequests, true)
                : null;
        this.breaker = breaker;
    }

    /**
     * A breaker that opens on an outage only (see {@link #isOutage}), or {@code null} when
     * {@code failureThreshold <= 0}, which turns it off.
     */
    public static SparqlCircuitBreaker outageBreaker(String endpointLabel, int failureThreshold, long cooldownMs) {
        if (failureThreshold <= 0) {
            return null;
        }
        return new SparqlCircuitBreaker(endpointLabel, failureThreshold, cooldownMs, HttpSparqlExecutor::isOutage);
    }

    /**
     * True when the endpoint gave no answer (timeout, refused connection, DNS or TLS failure) or
     * a gateway in front of it reported it down (502, 503, 504). Any other response, a 400 for a
     * bad query or a 500 for one heavy query, shows the endpoint is up: it must not open the
     * breaker for every other query. A busy local concurrency limit carries no cause and is not
     * an outage either.
     */
    static boolean isOutage(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof QueryExceptionHTTP e) {
                if (isOutageStatus(e.getStatusCode())) {
                    return true;
                }
                if (e.getStatusCode() > 0) {
                    return false;
                }
            } else if (t instanceof HttpException e) {
                if (isOutageStatus(e.getStatusCode())) {
                    return true;
                }
                if (e.getStatusCode() > 0) {
                    return false;
                }
            } else if (t instanceof HttpTimeoutException || t instanceof HttpConnectTimeoutException
                    || t instanceof ConnectException || t instanceof UnknownHostException
                    || t instanceof SSLException || t instanceof QueryCancelledException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /** No HTTP status at all (Jena uses negative codes), or a gateway reporting the upstream down. */
    private static boolean isOutageStatus(int status) {
        return status < 0 || status == 502 || status == 503 || status == 504;
    }

    /** Runs {@code action} under the breaker, if any, and then the concurrency limit. */
    private <T> T guarded(String operationLabel, Supplier<T> action) {
        if (breaker == null) {
            return withPermit(operationLabel, action);
        }
        return breaker.call(() -> withPermit(operationLabel, action));
    }

    /**
     * Convenience constructor without a shared client — Jena builds a per-call client.
     * Prefer {@link #HttpSparqlExecutor(String, String, int, HttpClient)} in production so
     * connections are pooled across round-trips.
     */
    public HttpSparqlExecutor(String endpointLabel, String endpointUrl, int timeoutMs) {
        this(endpointLabel, endpointUrl, timeoutMs, null);
    }

    /**
     * Runs {@code action} holding a permit when this endpoint is bounded, else runs it directly.
     * The acquire budget is the query timeout: waiting longer than a query may take is pointless,
     * and reporting unavailable is better than an unbounded queue behind a stalled endpoint.
     */
    private <T> T withPermit(String operationLabel, Supplier<T> action) {
        if (concurrencyLimiter == null) {
            return action.get();
        }
        boolean acquired;
        try {
            acquired = concurrencyLimiter.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SparqlEndpointUnavailableException(
                    endpointLabel, "Interrupted waiting for " + endpointLabel + " capacity", e);
        }
        if (!acquired) {
            log.warn("{} concurrency limit reached ({} permits) during {}; failing fast",
                    endpointLabel, concurrencyLimiter.availablePermits(), operationLabel);
            throw new SparqlEndpointUnavailableException(
                    endpointLabel, endpointLabel + " is busy, try again later");
        }
        try {
            return action.get();
        } finally {
            concurrencyLimiter.release();
        }
    }

    /** Upper bound of one probe, so probing stays well inside the breaker's cooldown. */
    static final int MAX_PROBE_TIMEOUT_MS = 10_000;

    private static final String PROBE_QUERY = "ASK { ?s ?p ?o }";

    private static final String ACCEPT_ENCODING = "gzip, deflate";

    private QueryExecutionHTTPBuilder service() {
        QueryExecutionHTTPBuilder builder = QueryExecutionHTTPBuilder.service(endpointUrl)
                .httpHeader("Accept-Encoding", ACCEPT_ENCODING);
        return httpClient != null ? builder.httpClient(httpClient) : builder;
    }

    /**
     * Run a SELECT, mapping the {@link ResultSet} with {@code mapper}. The mapper
     * is invoked while the {@link QueryExecution} is still open, so streaming
     * mappers are safe.
     */
    public <T> T select(String operationLabel, String query, Function<ResultSet, T> mapper) {
        requireConfigured();
        return guarded(operationLabel, () -> SparqlExceptionMapper.strict(
                operationLabel,
                SparqlEndpointUnavailableException.class,
                () -> {
                    try (QueryExecution qe = service()
                            .query(query)
                            .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                            .build()) {
                        return mapper.apply(qe.execSelect());
                    }
                },
                (msg, cause) -> new SparqlEndpointUnavailableException(endpointLabel, msg, cause)));
    }

    /**
     * Run an ASK and return its boolean result.
     *
     * <p>Useful where a SELECT of all-OPTIONAL fields cannot distinguish "resource absent"
     * from "resource present but unannotated" — both yield no usable bindings.
     */
    public boolean ask(String operationLabel, String query) {
        requireConfigured();
        return guarded(operationLabel, () -> executeAsk(operationLabel, query, timeoutMs));
    }

    /**
     * Asks the endpoint a trivial question when its breaker is open, so that a background thread and
     * not a user's request finds out that it is back. No call when the breaker is closed or off.
     */
    public void probeIfDown() {
        if (breaker == null || !isConfigured()) {
            return;
        }
        breaker.probe(() -> executeAsk(endpointLabel + " probe", PROBE_QUERY,
                Math.min(timeoutMs, MAX_PROBE_TIMEOUT_MS)));
    }

    private boolean executeAsk(String operationLabel, String query, int askTimeoutMs) {
        return SparqlExceptionMapper.strict(
                operationLabel,
                SparqlEndpointUnavailableException.class,
                () -> {
                    try (QueryExecution qe = service()
                            .query(query)
                            .timeout(askTimeoutMs, TimeUnit.MILLISECONDS)
                            .build()) {
                        return qe.execAsk();
                    }
                },
                (msg, cause) -> new SparqlEndpointUnavailableException(endpointLabel, msg, cause));
    }

    /**
     * Run a CONSTRUCT and return the result {@link Model}. Empty/null result models
     * are returned as {@link Optional#empty()}.
     */
    public Optional<Model> construct(String operationLabel, String query) {
        requireConfigured();
        return guarded(operationLabel, () -> SparqlExceptionMapper.strict(
                operationLabel,
                SparqlEndpointUnavailableException.class,
                () -> {
                    Model model = service()
                            .query(query)
                            .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                            .construct();
                    return (model == null || model.isEmpty()) ? Optional.empty() : Optional.of(model);
                },
                (msg, cause) -> new SparqlEndpointUnavailableException(endpointLabel, msg, cause)));
    }

    /**
     * Run a CONSTRUCT in lenient mode: any failure logs a warning and returns
     * {@link Optional#empty()}. For best-effort lookups (e.g. NKD publication
     * checks) where a failed query mustn't break the surrounding flow.
     */
    public Optional<Model> constructLenient(String operationLabel, String query) {
        if (!isConfigured()) {
            log.warn("{} endpoint not configured, skipping {}", endpointLabel, operationLabel);
            return Optional.empty();
        }
        // Lenient by contract: a busy or down endpoint degrades to empty like any other failure
        // here, rather than throwing into a best-effort caller. Going through the strict path
        // lets the breaker both see this call's outage and skip it while open.
        return SparqlExceptionMapper.lenient(operationLabel, () -> construct(operationLabel, query), Optional.empty());
    }

    public boolean isConfigured() {
        return endpointUrl != null && !endpointUrl.trim().isEmpty();
    }

    private void requireConfigured() {
        if (!isConfigured()) {
            throw new SparqlEndpointUnavailableException(
                    endpointLabel, endpointLabel + " endpoint not configured");
        }
    }
}
