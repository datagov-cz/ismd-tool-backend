package com.dia.ismdtoolbackend.service;

import com.dia.ismdtoolbackend.client.ValidationClient;
import com.dia.ismdtoolbackend.client.validation.ConvertibleFormat;
import com.dia.ismdtoolbackend.client.validation.ValidationConversionClient;
import com.dia.ismdtoolbackend.controller.dto.OntologyUploadResultDto;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.service.impl.OntologyUploadServiceFixture;
import com.dia.ismdtoolbackend.service.impl.OntologyUploadServiceImpl;
import org.apache.jena.ontology.OntModel;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An XLSX / Archi / EA upload runs the unchanged upload pipeline on the converter's Turtle, and its validation
 * report is requested for the stored vocabulary, as for a Turtle upload. The converter's output is recorded from
 * the validator for the example files in {@code upload-conversion}; only PG and TDB2 are mocked.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Upload of a file converted by the validator")
class OntologyUploadConversionTest {

    private ValidationConversionClient conversionClient;
    private ValidationClient validationClient;
    private OntologyUploadServiceImpl service;
    private Model stored;

    @BeforeEach
    void setUp() {
        OntologyUploadServiceFixture fixture = new OntologyUploadServiceFixture();
        conversionClient = fixture.conversionClient();
        validationClient = fixture.validationClient();
        OntologyMetadataRepository ontologyMetadataRepository = fixture.ontologyMetadataRepository();
        ConceptMetadataRepository conceptMetadataRepository = fixture.conceptMetadataRepository();
        JenaTDB2Repository jenaTDB2Repository = fixture.jenaTDB2Repository();
        service = fixture.build();

        OntologyMetadataEntity entity = new OntologyMetadataEntity();
        entity.setId(1L);
        lenient().when(ontologyMetadataRepository.findBySlug(anyString())).thenReturn(Optional.empty());
        lenient().when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).thenReturn(entity);
        lenient().when(ontologyMetadataRepository.findById(1L)).thenReturn(Optional.of(entity));
        lenient().when(conceptMetadataRepository.findByConceptIri(anyString())).thenReturn(Optional.empty());
        lenient().when(conceptMetadataRepository.findBySlug(anyString())).thenReturn(Optional.empty());
        lenient().when(validationClient.requestValidationLenient(anyString(), anyString())).thenReturn(Optional.empty());
        lenient().doAnswer(invocation -> {
            StringWriter out = new StringWriter();
            invocation.<OntModel>getArgument(1).write(out, "N-TRIPLE");
            stored = turtle(out.toString(), Lang.NTRIPLES);
            return null;
        }).when(jenaTDB2Repository).putOntologyModel(anyString(), any(OntModel.class));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "excel-vocabulary.xlsx, XLSX",
            "excel-codelists.xlsx, XLSX",
            "archi-vocabulary.xml, XML",
            "ea-codelists.xml, XML",
            "ea-vocabulary.xmi, XMI"
    })
    @DisplayName("a valid file is stored exactly as converted, and validated as stored")
    void convertedVocabularyIsStoredAndValidated(String fileName, ConvertibleFormat format) throws Exception {
        String converted = convertedTurtle(fileName);
        byte[] bytes = example("happy/" + fileName);
        when(conversionClient.convertToTurtle(bytes, format)).thenReturn(converted);

        OntologyUploadResultDto result = upload(fileName, bytes);

        assertThat(result.rejectedConcepts()).isEmpty();
        assertThat(stored.isIsomorphicWith(turtle(converted, Lang.TURTLE)))
                .as("stored graph is the converted vocabulary").isTrue();
        ArgumentCaptor<String> validated = ArgumentCaptor.forClass(String.class);
        verify(validationClient).requestValidationLenient(validated.capture(), anyString());
        assertThat(turtle(validated.getValue(), Lang.TURTLE).isIsomorphicWith(stored))
                .as("the report is requested for the stored vocabulary").isTrue();
    }

    /**
     * Files the converter loosens instead of refusing: an unknown datatype becomes {@code rdfs:Literal} and an invalid
     * identifier a generated IRI. Nothing here breaks an upload rule, so the vocabulary is stored and the post-upload
     * report is what tells the user.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "excel-unknown-datatype.xlsx",
            "excel-invalid-identifier.xlsx"
    })
    @DisplayName("a file the converter loosened is stored as converted and validated as stored")
    void loosenedFileIsStoredAndValidated(String fileName) throws Exception {
        String converted = convertedTurtle(fileName);
        byte[] bytes = example("unhappy/" + fileName);
        when(conversionClient.convertToTurtle(bytes, ConvertibleFormat.XLSX)).thenReturn(converted);

        OntologyUploadResultDto result = upload(fileName, bytes);

        assertThat(result.rejectedConcepts()).isEmpty();
        assertThat(stored.isIsomorphicWith(turtle(converted, Lang.TURTLE))).isTrue();
        verify(validationClient).requestValidationLenient(anyString(), anyString());
    }

    private OntologyUploadResultDto upload(String fileName, byte[] bytes) throws IOException {
        return service.uploadFromFile(new MockMultipartFile("file", fileName, null, bytes), "user", null, null);
    }

    private static String convertedTurtle(String fileName) throws IOException {
        String response = new String(example("responses/" + fileName + ".json"), StandardCharsets.UTF_8);
        return JsonMapper.builder().build().readTree(response).path("data").path("output").asString();
    }

    private static byte[] example(String path) throws IOException {
        try (InputStream in = OntologyUploadConversionTest.class.getResourceAsStream("/upload-conversion/" + path)) {
            if (in == null) {
                throw new IllegalStateException("Missing example " + path);
            }
            return in.readAllBytes();
        }
    }

    private static Model turtle(String content, Lang lang) {
        Model model = ModelFactory.createDefaultModel();
        RDFParser.fromString(content, lang).parse(model);
        return model;
    }
}
