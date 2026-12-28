package com.dia.ismdtoolbackend.config;

import lombok.Data;

/**
 * Outage circuit breaker of one external SPARQL endpoint. After {@code failureThreshold}
 * consecutive outages, calls fail at once for {@code cooldownMs}; then one trial call goes
 * through. A threshold of 0 or less turns the breaker off.
 */
@Data
public class SparqlCircuitBreakerProperties {
    private int failureThreshold = 3;
    private long cooldownMs = 60000;
}
