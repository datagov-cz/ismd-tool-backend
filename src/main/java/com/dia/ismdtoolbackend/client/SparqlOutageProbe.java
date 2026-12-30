package com.dia.ismdtoolbackend.client;

import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Checks in the background whether NKD and NKOD are back while their breakers are open. The delay plus
 * both probe timeouts (10 s each at most) must stay below the breakers' cooldown: then the cooldown
 * never runs out during an outage and no user's request waits for the timeout as the trial call.
 */
@Component
@RequiredArgsConstructor
public class SparqlOutageProbe {

    private final NkdSparqlClient nkdSparqlClient;
    private final NkodSparqlClient nkodSparqlClient;

    @Scheduled(fixedDelayString = "${sparql.outage-probe.delay-ms:20000}")
    public void probe() {
        nkdSparqlClient.probeIfDown();
        nkodSparqlClient.probeIfDown();
    }
}
