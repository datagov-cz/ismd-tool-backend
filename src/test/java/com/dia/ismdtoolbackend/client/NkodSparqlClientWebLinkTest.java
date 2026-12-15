package com.dia.ismdtoolbackend.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Catalogue links reach the FE as links, so only http(s) passes. */
class NkodSparqlClientWebLinkTest {

    @ParameterizedTest
    @ValueSource(strings = {"https://data.example.cz/a.csv", "http://data.example.cz/a.csv", "HTTPS://X.CZ/a"})
    void httpAndHttpsPass(String url) {
        assertThat(NkodSparqlClient.webLink(url)).isEqualTo(url);
    }

    @ParameterizedTest
    @ValueSource(strings = {"javascript:alert(1)", " JavaScript:alert(1)", "data:text/html,<b>x</b>",
            "file:///etc/passwd", "ftp://ftp.example.cz/a.csv", "vbscript:x"})
    void otherSchemesAreDropped(String url) {
        assertThat(NkodSparqlClient.webLink(url)).isNull();
    }

    @Test
    void nullStaysNull() {
        assertThat(NkodSparqlClient.webLink(null)).isNull();
    }
}
