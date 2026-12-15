package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.validation.ConvertibleFormat;
import com.dia.ismdtoolbackend.client.validation.ValidationConversionClient;
import com.dia.ismdtoolbackend.exception.EmptyFileException;
import com.dia.ismdtoolbackend.exception.OntologyUploadParseTimeoutException;
import com.dia.ismdtoolbackend.exception.ValidationServiceUnavailableException;
import com.dia.ismdtoolbackend.exception.UnsupportedRdfFormatException;
import org.apache.jena.rdf.model.Model;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Which uploads go to the validator's converter, decided by the file's extension. */
@DisplayName("UploadFileReader - conversion routing")
class UploadFileReaderConversionTest {

    private static final String CONVERTED = """
            <https://slovník.gov.cz/agendový/999> a <https://slovník.gov.cz/generický/datový-slovník-ofn-slovníků/pojem/slovník> .
            """;
    private static final byte[] BYTES = "file bytes".getBytes(StandardCharsets.UTF_8);

    private final ValidationConversionClient conversionClient = mock(ValidationConversionClient.class);
    private final UploadFileReader reader = new UploadFileReader("10MB", 10, conversionClient);

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource({
            "slovník.xlsx, XLSX",
            "SLOVNÍK.XLSX, XLSX",
            "archi-export.xml, XML",
            "ea-export.xmi, XMI"
    })
    @DisplayName("a convertible file is converted and the returned Turtle parsed")
    void convertibleFileIsConverted(String fileName, ConvertibleFormat format) throws Exception {
        when(conversionClient.convertToTurtle(BYTES, format)).thenReturn(CONVERTED);

        Model model = reader.read(new MockMultipartFile("file", fileName, "application/octet-stream", BYTES));

        assertThat(model.size()).isEqualTo(1);
        verify(conversionClient).convertToTurtle(BYTES, format);
    }

    @Test
    @DisplayName("Turtle is parsed as it is, without the validator")
    void turtleIsNotConverted() throws Exception {
        Model model = reader.read(new MockMultipartFile("file", "slovník.ttl", "text/turtle",
                CONVERTED.getBytes(StandardCharsets.UTF_8)));

        assertThat(model.size()).isEqualTo(1);
        verifyNoInteractions(conversionClient);
    }

    @Test
    @DisplayName("an XLSX served with an RDF content type is still converted: the extension decides")
    void extensionWinsOverContentType() throws Exception {
        when(conversionClient.convertToTurtle(any(), any())).thenReturn(CONVERTED);

        reader.read(new MockMultipartFile("file", "slovník.xlsx", "text/turtle", BYTES));

        verify(conversionClient).convertToTurtle(BYTES, ConvertibleFormat.XLSX);
    }

    @Test
    @DisplayName("another format is refused before the validator is called")
    void otherFormatIsRefused() {
        MockMultipartFile csv = new MockMultipartFile("file", "slovník.csv", "text/csv", BYTES);

        assertThatThrownBy(() -> reader.read(csv)).isInstanceOf(UnsupportedRdfFormatException.class);
        verifyNoInteractions(conversionClient);
    }

    @Test
    @DisplayName("an empty XLSX is refused before the validator is called")
    void emptyFileIsRefused() {
        MockMultipartFile empty = new MockMultipartFile("file", "slovník.xlsx", "application/octet-stream", new byte[0]);

        assertThatThrownBy(() -> reader.read(empty)).isInstanceOf(EmptyFileException.class);
        verifyNoInteractions(conversionClient);
    }

    @Test
    @DisplayName("converted Turtle that does not parse is the validator's fault, not the file's")
    void unparseableConversionIsTheValidatorsFault() {
        when(conversionClient.convertToTurtle(any(), any())).thenReturn("this is not turtle");

        assertThatThrownBy(() -> reader.read(new MockMultipartFile("file", "slovník.xlsx", null, BYTES)))
                .isInstanceOf(ValidationServiceUnavailableException.class);
    }

    @Test
    @DisplayName("the conversion spends the parse deadline: a conversion past it leaves no time to parse")
    void conversionAndParseShareOneDeadline() {
        UploadFileReader oneSecond = new UploadFileReader("10MB", 1, conversionClient);
        when(conversionClient.convertToTurtle(any(), any())).thenAnswer(call -> {
            Thread.sleep(1_100);
            return CONVERTED;
        });

        assertThatThrownBy(() -> oneSecond.read(new MockMultipartFile("file", "slovník.xlsx", null, BYTES)))
                .isInstanceOf(OntologyUploadParseTimeoutException.class);
    }
}
