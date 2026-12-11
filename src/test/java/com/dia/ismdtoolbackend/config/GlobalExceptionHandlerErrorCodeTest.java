package com.dia.ismdtoolbackend.config;

import org.apache.jena.ontology.OntologyException;
import com.dia.ismdtoolbackend.controller.dto.ApiResponseDto;
import com.dia.ismdtoolbackend.controller.dto.UploadConversionFailureDto;
import com.dia.ismdtoolbackend.enums.ErrorCode;
import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.exception.UploadConversionFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.stubbing.Answer;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.client.RestClientResponseException;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * Every error response carries a code and a message, and travels with the code's own status. Each handler
 * is invoked with an exception that has no message, so a handler that bypasses {@link ErrorCode} fails here.
 */
class GlobalExceptionHandlerErrorCodeTest {

    /** The advices whose handlers build their response through {@link ErrorResponses}. */
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    private static final List<Object> ADVICES = List.of(new GlobalExceptionHandler(), new DiagramExceptionHandler());

    /** Deep stubs for the handlers that read a payload, but no cause chain for the logger to walk. */
    private static final Answer<Object> MESSAGELESS = invocation -> {
        Class<?> returnType = invocation.getMethod().getReturnType();
        if (returnType.isArray()) {
            return Array.newInstance(returnType.getComponentType(), 0);
        }
        if (Throwable.class.isAssignableFrom(returnType) || returnType == String.class) {
            return null;
        }
        if (returnType == HttpStatusCode.class) {
            return HttpStatus.NOT_FOUND;
        }
        return RETURNS_DEEP_STUBS.answer(invocation);
    };

    static Stream<Method> handlers() {
        return ADVICES.stream()
                .flatMap(advice -> Arrays.stream(advice.getClass().getDeclaredMethods()))
                .filter(m -> m.isAnnotationPresent(ExceptionHandler.class));
    }

    private static Object adviceDeclaring(Method method) {
        return ADVICES.stream().filter(a -> a.getClass() == method.getDeclaringClass()).findFirst().orElseThrow();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("handlers")
    void everyHandlerReturnsACodeAndAMessage(Method method) throws Exception {
        Class<?> exceptionType = method.getParameterTypes()[0];
        Object exception = mock(exceptionType, MESSAGELESS);

        ResponseEntity<?> response = (ResponseEntity<?>) method.invoke(adviceDeclaring(method), exception);
        ApiResponseDto<?> body = (ApiResponseDto<?>) response.getBody();

        assertThat(body).isNotNull();
        assertThat(body.isSuccess()).isFalse();
        assertThat(body.getErrorCode()).as("error code").isNotNull();
        assertThat(body.getMessage()).as("message").isNotBlank();
        // The one handler that relays an upstream status rather than its code's own.
        if (exceptionType != RestClientResponseException.class) {
            assertThat(response.getStatusCode()).isEqualTo(body.getErrorCode().getStatus());
        }
    }

    private static final String INTERNAL_DETAIL = "ERROR: duplicate key value violates unique constraint uk_x";

    /** An exception whose message stands for internal detail: SQL, a store response, a wrapped cause. */
    private static final Answer<Object> LEAKY = invocation -> {
        String name = invocation.getMethod().getName();
        if (name.equals("getMessage") || name.equals("getLocalizedMessage")) {
            return INTERNAL_DETAIL;
        }
        return MESSAGELESS.answer(invocation);
    };


    @ParameterizedTest(name = "{0}")
    @MethodSource("handlers")
    void noServerErrorRelaysTheExceptionMessage(Method method) throws Exception {
        Object exception = mock(method.getParameterTypes()[0], LEAKY);

        ResponseEntity<?> response = (ResponseEntity<?>) method.invoke(adviceDeclaring(method), exception);
        ApiResponseDto<?> body = (ApiResponseDto<?>) response.getBody();

        if (response.getStatusCode().is5xxServerError()) {
            assertThat(body.getMessage()).doesNotContain(INTERNAL_DETAIL);
        }
    }

    @Test
    void ownMessage_keepsTheTextOfAnExceptionThisApplicationThrew() {
        IllegalArgumentException ours = new IllegalArgumentException("Neplatný identifikátor právního aktu.");

        assertThat(ErrorResponses.ownMessage(ours)).isEqualTo("Neplatný identifikátor právního aktu.");
    }

    @Test
    void ownMessage_dropsTheTextOfAnExceptionALibraryThrew() {
        IllegalArgumentException library = catchThrowableOfType(IllegalArgumentException.class,
                () -> UUID.fromString("not-a-uuid"));

        assertThat(ErrorResponses.ownMessage(library)).isNull();
    }

    @Test
    void ownMessage_dropsTheTextWhenTheStackTraceIsMissing() {
        IllegalArgumentException traceless = new IllegalArgumentException("x");
        traceless.setStackTrace(new StackTraceElement[0]);

        assertThat(ErrorResponses.ownMessage(traceless)).isNull();
    }

    @Test
    void jenaOntologyException_answers500WithTheDefaultMessageOnly() {
        ResponseEntity<ApiResponseDto<Void>> response =
                handler.handleOntologyException(new OntologyException(INTERNAL_DETAIL));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody().getErrorCode()).isEqualTo(ErrorCode.ONTOLOGY_PROCESSING_FAILED);
        assertThat(response.getBody().getMessage())
                .isEqualTo(ErrorCode.ONTOLOGY_PROCESSING_FAILED.getDefaultMessage());
    }

    @Test
    void ontologyInput_answers400WithItsMessage() {
        ResponseEntity<ApiResponseDto<Void>> response =
                handler.handleOntologyInput(new OntologyInputException("IRI slovníku není platné."));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().getErrorCode()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(response.getBody().getMessage()).isEqualTo("IRI slovníku není platné.");
    }

    @Test
    void ontologyProcessing_answers500WithTheDefaultMessageOnly() {
        ResponseEntity<ApiResponseDto<Void>> response = handler.handleOntologyProcessing(
                new OntologyProcessingException(INTERNAL_DETAIL, new IllegalStateException(INTERNAL_DETAIL)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody().getErrorCode()).isEqualTo(ErrorCode.ONTOLOGY_PROCESSING_FAILED);
        assertThat(response.getBody().getMessage())
                .isEqualTo(ErrorCode.ONTOLOGY_PROCESSING_FAILED.getDefaultMessage());
    }

    @Test
    void uploadConversionFailed_answers400WithTheValidatorReasonAndCode() {
        ResponseEntity<ApiResponseDto<UploadConversionFailureDto>> response = handler.handleUploadConversionFailed(
                new UploadConversionFailedException("Soubor se nepodařilo převést: Chybí list.", "EXCEL_READ_FAILED"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().getErrorCode()).isEqualTo(ErrorCode.UPLOAD_CONVERSION_FAILED);
        assertThat(response.getBody().getMessage()).isEqualTo("Soubor se nepodařilo převést: Chybí list.");
        assertThat(response.getBody().getData()).isEqualTo(new UploadConversionFailureDto("EXCEL_READ_FAILED"));
    }

    @ParameterizedTest
    @EnumSource(ErrorCode.class)
    void everyCodeIsAnErrorStatusWithAMessage(ErrorCode code) {
        assertThat(code.getStatus().isError()).isTrue();
        assertThat(code.getDefaultMessage()).isNotBlank();
    }
}
