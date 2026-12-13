package com.dia.ismdtoolbackend.client.validation;

import com.dia.ismdtoolbackend.config.ValidationServiceConfig;
import com.dia.ismdtoolbackend.exception.OntologyUploadParseTimeoutException;
import com.dia.ismdtoolbackend.exception.UploadConversionFailedException;
import com.dia.ismdtoolbackend.exception.ValidationServiceUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;

/**
 * Converts an uploaded XLSX / Archi XML / EA XMI file to an OFN vocabulary in Turtle through the validator's
 * upload conversion, which runs no SHACL or NKD check: the upload's validation report is requested for the
 * stored vocabulary, as for a Turtle upload.
 *
 * <p>The file goes as the {@code file} part only. A read timeout is the file's cost, not an outage, so it
 * answers as a too-long upload and leaves the shared breaker alone.
 */
@Component
@Slf4j
public class ValidationConversionClient {

    static final String CONVERT_PATH = "/api/converter/upload-conversion";

    /** The validator's code for a file its converter failed on; it travels with a 500. */
    private static final String VALIDATOR_CONVERSION_FAILED = "CONVERSION_FAILED";

    private final String validationServiceUrl;
    private final long readTimeoutSeconds;
    private final RestClient validationConversionRestClient;
    private final ValidationCallExecutor callExecutor;
    private final ObjectMapper objectMapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    public ValidationConversionClient(ValidationServiceConfig config,
                                      RestClient validationConversionRestClient,
                                      ValidationCallExecutor callExecutor) {
        this.validationServiceUrl = config.getUrl();
        this.readTimeoutSeconds = config.getConversionReadTimeout().toSeconds();
        this.validationConversionRestClient = validationConversionRestClient;
        this.callExecutor = callExecutor;
    }

    /**
     * The converted vocabulary as Turtle. A file the validator refuses throws
     * {@link UploadConversionFailedException}; an unreachable validator, or one that answers without a
     * vocabulary, throws {@link ValidationServiceUnavailableException}.
     */
    public String convertToTurtle(byte[] content, ConvertibleFormat format) {
        log.debug("Requesting conversion of an uploaded {} file ({} bytes)", format, content.length);
        ConversionResponse response = callExecutor.strict("conversion of an uploaded " + format + " file",
                () -> post(content, format));
        String turtle = response == null || response.data() == null ? null : response.data().output();
        if (turtle == null || turtle.isBlank()) {
            throw new ValidationServiceUnavailableException("Validační služba",
                    "Validator converted an uploaded " + format + " file but returned no vocabulary");
        }
        return turtle;
    }

    private ConversionResponse post(byte[] content, ConvertibleFormat format) {
        HttpHeaders partHeaders = new HttpHeaders();
        partHeaders.setContentType(format.partType());
        partHeaders.setContentDispositionFormData("file", format.partFileName());
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", new HttpEntity<>(new ByteArrayResource(content), partHeaders));
        try {
            return validationConversionRestClient.post()
                    .uri(validationServiceUrl + CONVERT_PATH)
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(body)
                    .retrieve()
                    .body(ConversionResponse.class);
        } catch (HttpClientErrorException e) {
            throw refused(e);
        } catch (HttpServerErrorException e) {
            ValidatorErrorResponse error = parseError(e);
            if (error != null && VALIDATOR_CONVERSION_FAILED.equals(error.errorCode())) {
                throw refused(e);
            }
            throw e;
        } catch (ResourceAccessException e) {
            if (isReadTimeout(e)) {
                log.warn("Validator did not convert an uploaded {} file within {} s", format, readTimeoutSeconds);
                throw new OntologyUploadParseTimeoutException("Převod souboru na slovník překročil časový limit ("
                        + readTimeoutSeconds + " s).");
            }
            throw e;
        }
    }

    private static boolean isReadTimeout(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpTimeoutException && !(cause instanceof HttpConnectTimeoutException)) {
                return true;
            }
        }
        return false;
    }

    private UploadConversionFailedException refused(RestClientResponseException e) {
        ValidatorErrorResponse error = parseError(e);
        String reason = error == null ? null : error.message();
        String errorCode = error == null ? null : error.errorCode();
        log.warn("Validator refused to convert an uploaded file: {} {} {}", e.getStatusCode(), errorCode, reason);
        String message = reason == null || reason.isBlank()
                ? null
                : "Soubor se nepodařilo převést na slovník dle OFN Slovníky: " + reason;
        return new UploadConversionFailedException(message, errorCode);
    }

    private ValidatorErrorResponse parseError(RestClientResponseException e) {
        try {
            return objectMapper.readValue(e.getResponseBodyAsString(), ValidatorErrorResponse.class);
        } catch (RuntimeException notJson) {
            return null;
        }
    }

    /** The validator's {@code ApiResponseDto<ConversionResponseDto>}; only the vocabulary is read. */
    record ConversionResponse(Data data) {
        record Data(String output) {
        }
    }
}
