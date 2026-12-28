package com.dia.ismdtoolbackend.config;

import com.dia.ismdtoolbackend.exception.SparqlEndpointUnavailableException;
import com.dia.ismdtoolbackend.utility.sparql.HttpSparqlExecutor;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.http.HttpClient;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExternalSparqlConfigTest {

    @RegisterExtension
    static final WireMockExtension WM = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @Test
    void nkdExecutorStopsCallingNkdOnceItIsDown() {
        NkdConfig config = new NkdConfig();
        config.getSparql().setEndpoint(WM.baseUrl() + "/sparql");
        config.getSparql().getCircuitBreaker().setFailureThreshold(2);
        HttpSparqlExecutor nkd = new ExternalSparqlConfig().nkdSparqlExecutor(config, HttpClient.newHttpClient());
        WM.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(504)));

        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> nkd.ask("NKD probe", "ASK { ?s ?p ?o }"))
                    .isInstanceOf(SparqlEndpointUnavailableException.class);
        }

        WM.verify(2, anyRequestedFor(anyUrl()));
    }
}
