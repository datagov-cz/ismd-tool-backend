package com.dia.ismdtoolbackend.client.validation;

import com.dia.ismdtoolbackend.config.ValidationServiceConfig;
import com.dia.ismdtoolbackend.exception.OntologyUploadParseTimeoutException;
import com.dia.ismdtoolbackend.exception.UploadConversionFailedException;
import com.dia.ismdtoolbackend.exception.ValidationServiceUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.twice;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * The converter call. The response bodies in {@code upload-conversion/responses} are recorded from the validator's
 * upload conversion (branch {@code feat/conversion-refuse-duplicate-names}) for the example files beside them.
 */
@DisplayName("ValidationConversionClient")
class ValidationConversionClientTest {

    private static final String CONVERT_URL =
            "http://validator/validujeme/api/converter/upload-conversion";
    private static final byte[] FILE = "PK file bytes".getBytes(StandardCharsets.UTF_8);

    private MockRestServiceServer server;
    private ValidationConversionClient client;

    @BeforeEach
    void setUp() {
        ValidationServiceConfig config = new ValidationServiceConfig();
        config.setUrl("http://validator/validujeme");
        config.getBreaker().setFailureThreshold(1);
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new ValidationConversionClient(config, builder.build(), new ValidationCallExecutor(config));
    }

    @Test
    @DisplayName("sends the file part only, named by format, and returns the converted vocabulary")
    void returnsConvertedVocabulary() throws IOException {
        String recorded = response("excel-vocabulary.xlsx.json");
        server.expect(requestTo(CONVERT_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.MULTIPART_FORM_DATA))
                .andExpect(request -> {
                    String body = ((MockClientHttpRequest) request).getBodyAsString();
                    assertThat(body)
                            .contains("name=\"file\"; filename=\"vocabulary.xlsx\"")
                            .contains("Content-Type: application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                            .contains("PK file bytes")
                            .doesNotContain("fileUrl");
                })
                .andRespond(withSuccess(recorded, MediaType.APPLICATION_JSON));

        String turtle = client.convertToTurtle(FILE, ConvertibleFormat.XLSX);

        assertThat(turtle).isEqualTo(
                JsonMapper.builder().build().readTree(recorded).path("data").path("output").asString());
        server.verify();
    }

    @Test
    @DisplayName("an XMI or XML file goes as XML, the only part type the validator reads the header of")
    void xmlFormatsGoAsXml() throws IOException {
        server.expect(twice(), request -> assertThat(((MockClientHttpRequest) request).getBodyAsString())
                        .contains("Content-Type: application/xml"))
                .andRespond(withSuccess(response("ea-vocabulary.xmi.json"), MediaType.APPLICATION_JSON));

        assertThat(client.convertToTurtle(FILE, ConvertibleFormat.XMI)).isNotBlank();
        assertThat(client.convertToTurtle(FILE, ConvertibleFormat.XML)).isNotBlank();
        server.verify();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "archi-no-vocabulary-name.xml", "archi-truncated.xml", "broken.xlsx", "excel-missing-sheets.xlsx",
            "excel-no-vocabulary-name.xlsx", "excel-property-and-relationship-same-name.xlsx",
            "excel-property-domain-missing-class.xlsx", "excel-unknown-class-type.xlsx", "not-a-vocabulary.xml"
    })
    @DisplayName("a file the validator refuses fails the conversion with the validator's code and reason")
    void refusedFileCarriesTheValidatorReason(String fileName) throws IOException {
        String recorded = response(fileName + ".json");
        JsonNode body = JsonMapper.builder().build().readTree(recorded);
        HttpStatus status = "UNSUPPORTED_FORMAT".equals(body.path("errorCode").asString())
                ? HttpStatus.UNSUPPORTED_MEDIA_TYPE : HttpStatus.BAD_REQUEST;
        server.expect(requestTo(CONVERT_URL)).andRespond(withStatus(status)
                .contentType(MediaType.APPLICATION_JSON).body(recorded));

        assertThatThrownBy(() -> client.convertToTurtle(FILE, ConvertibleFormat.XLSX))
                .isInstanceOfSatisfying(UploadConversionFailedException.class, e -> {
                    assertThat(e.getValidatorErrorCode()).isEqualTo(body.path("errorCode").asString());
                    assertThat(e.getMessage()).isEqualTo("Soubor se nepodařilo převést na slovník dle OFN Slovníky: "
                            + body.path("message").asString());
                });
    }

    @Test
    @DisplayName("the converter's own failure travels with a 500 but is a refusal of the file")
    void converterFailureIsRefused() {
        server.expect(requestTo(CONVERT_URL)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"success\":false,\"errorCode\":\"CONVERSION_FAILED\","
                        + "\"message\":\"Během konverze Excel souboru došlo k nečekané chybě.\"}"));

        assertThatThrownBy(() -> client.convertToTurtle(FILE, ConvertibleFormat.XLSX))
                .isInstanceOfSatisfying(UploadConversionFailedException.class,
                        e -> assertThat(e.getValidatorErrorCode()).isEqualTo("CONVERSION_FAILED"));
    }

    @Test
    @DisplayName("refusals do not open the breaker: the validator answered")
    void refusalsDoNotTripTheBreaker() throws IOException {
        server.expect(twice(), requestTo(CONVERT_URL)).andRespond(withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON).body(response("broken.xlsx.json")));

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> client.convertToTurtle(FILE, ConvertibleFormat.XLSX))
                    .isInstanceOf(UploadConversionFailedException.class);
        }
        server.verify();
    }

    @Test
    @DisplayName("a read timeout is a too-long upload and does not open the breaker")
    void readTimeoutIsTooLongNotAnOutage() {
        server.expect(twice(), requestTo(CONVERT_URL)).andRespond(withException(
                new HttpTimeoutException("request timed out")));

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> client.convertToTurtle(FILE, ConvertibleFormat.XLSX))
                    .isInstanceOf(OntologyUploadParseTimeoutException.class)
                    .hasMessage("Převod souboru na slovník překročil časový limit (30 s).");
        }
        server.verify();
    }

    @Test
    @DisplayName("a connect timeout means the validator is unavailable")
    void connectTimeoutIsUnavailable() {
        server.expect(requestTo(CONVERT_URL)).andRespond(withException(
                new HttpConnectTimeoutException("connect timed out")));

        assertThatThrownBy(() -> client.convertToTurtle(FILE, ConvertibleFormat.XLSX))
                .isInstanceOf(ValidationServiceUnavailableException.class);
    }

    @Test
    @DisplayName("any other 5xx means the validator is unavailable")
    void otherServerErrorIsUnavailable() {
        server.expect(requestTo(CONVERT_URL)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"success\":false,\"errorCode\":\"INTERNAL_ERROR\",\"message\":\"Nastala neočekávaná chyba.\"}"));

        assertThatThrownBy(() -> client.convertToTurtle(FILE, ConvertibleFormat.XLSX))
                .isInstanceOf(ValidationServiceUnavailableException.class);
    }

    @Test
    @DisplayName("a gateway error page means the validator is unavailable")
    void gatewayErrorIsUnavailable() {
        server.expect(requestTo(CONVERT_URL)).andRespond(withStatus(HttpStatus.BAD_GATEWAY)
                .contentType(MediaType.TEXT_HTML).body("<html>502 Bad Gateway</html>"));

        assertThatThrownBy(() -> client.convertToTurtle(FILE, ConvertibleFormat.XLSX))
                .isInstanceOf(ValidationServiceUnavailableException.class);
    }

    @Test
    @DisplayName("a success without a vocabulary is unusable, so the validator is unavailable")
    void successWithoutVocabularyIsUnavailable() {
        server.expect(requestTo(CONVERT_URL)).andRespond(withSuccess(
                "{\"success\":true,\"data\":{\"output\":null,\"validationResults\":{}}}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.convertToTurtle(FILE, ConvertibleFormat.XLSX))
                .isInstanceOf(ValidationServiceUnavailableException.class);
    }

    static String response(String name) throws IOException {
        try (InputStream in = ValidationConversionClientTest.class
                .getResourceAsStream("/upload-conversion/responses/" + name)) {
            if (in == null) {
                throw new IllegalStateException("Missing recorded response " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
