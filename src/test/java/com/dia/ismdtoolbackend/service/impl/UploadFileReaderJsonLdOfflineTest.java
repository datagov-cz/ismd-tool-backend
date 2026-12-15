package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.exception.OntologyUploadParseException;
import com.dia.ismdtoolbackend.ofn.OfnSpecification;
import com.sun.net.httpserver.HttpServer;
import org.apache.jena.rdf.model.Model;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** An uploaded JSON-LD document never makes the backend fetch its context. */
class UploadFileReaderJsonLdOfflineTest {

    private final UploadFileReader reader = new UploadFileReader("10MB", 10, null);
    private final AtomicInteger hits = new AtomicInteger();
    private HttpServer server;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] body = "{\"@context\":{\"name\":\"http://schema.org/name\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/ld+json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private static MockMultipartFile jsonLd(String json) {
        return new MockMultipartFile("file", "slovnik.jsonld", "application/ld+json",
                json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aRemoteContextIsRefusedWithoutARequest() {
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/context.jsonld";
        MockMultipartFile file = jsonLd("{\"@context\":\"" + url + "\",\"@id\":\"https://example.org/x\",\"name\":\"x\"}");

        assertThatThrownBy(() -> reader.read(file)).isInstanceOf(OntologyUploadParseException.class);
        assertThat(hits).hasValue(0);
    }

    @Test
    void theOfnContextResolvesToTheBundledCopy() throws Exception {
        String context = OfnSpecification.bundled().contextUrl();
        MockMultipartFile file = jsonLd("{\"@context\":\"" + context + "\","
                + "\"iri\":\"https://example.org/slovnik\",\"typ\":\"Slovník\"}");

        Model model = reader.read(file);

        assertThat(model.isEmpty()).isFalse();
    }
}
