package com.dia.ismdtoolbackend.client;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import java.io.IOException;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class SparqlOutageProbeTest {

    private static final long BOTH_PROBE_TIMEOUTS_MS = 20_000;

    @Test
    void probesBothEndpoints() {
        NkdSparqlClient nkd = mock(NkdSparqlClient.class);
        NkodSparqlClient nkod = mock(NkodSparqlClient.class);

        new SparqlOutageProbe(nkd, nkod).probe();

        verify(nkd).probeIfDown();
        verify(nkod).probeIfDown();
    }

    @Test
    void shippedDelayKeepsTheCooldownFromRunningOut() throws IOException {
        Properties shipped = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
        long delay = Long.parseLong(shipped.getProperty("sparql.outage-probe.delay-ms"));

        assertThat(delay + BOTH_PROBE_TIMEOUTS_MS)
                .isLessThan(Long.parseLong(shipped.getProperty("nkd.sparql.circuit-breaker.cooldown-ms")))
                .isLessThan(Long.parseLong(shipped.getProperty("nkod.sparql.circuit-breaker.cooldown-ms")));
    }
}
