package com.dia.ismdtoolbackend.service;

import com.dia.ismdtoolbackend.client.ValidationClient;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.enums.NormalizeMode;
import com.dia.ismdtoolbackend.exception.OntologyAlreadyExistsException;
import com.dia.ismdtoolbackend.exception.OntologyUploadException;
import com.dia.ismdtoolbackend.exception.OntologyUploadFileTooLargeException;
import com.dia.ismdtoolbackend.exception.OntologyUploadMetadataException;
import com.dia.ismdtoolbackend.exception.OntologyUploadMissingIriException;
import com.dia.ismdtoolbackend.exception.OntologyUploadParseException;
import com.dia.ismdtoolbackend.exception.OntologyUploadRdfStoreException;
import com.dia.ismdtoolbackend.mapper.OntologyMetadataMapper;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.service.impl.OntologyUploadServiceFixture;
import com.dia.ismdtoolbackend.service.impl.OntologyUploadServiceImpl;
import com.dia.ismdtoolbackend.utility.published.PublishedResourceUtil;
import org.apache.jena.ontology.OntModel;
import org.apache.jena.ontology.OntModelSpec;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.riot.Lang;
import org.apache.jena.vocabulary.OWL;
import org.apache.jena.vocabulary.RDF;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for transactional boundary edge cases in OntologyUploadServiceImpl:
 * - TDB2 cleanup on metadata save failure
 * - Exception propagation with proper messages
 * - Model resource cleanup on failure paths
 */
@ExtendWith(MockitoExtension.class)
class OntologyUploadTransactionalTest {

    private OntologyMetadataMapper ontologyMetadataMapper;
    private OntologyMetadataRepository ontologyMetadataRepository;
    private ConceptMetadataRepository conceptMetadataRepository;
    private ValidationClient validationClient;
    private JenaTDB2Repository jenaTDB2Repository;
    private PublishedResourceUtil deviationChecker;

    private OntologyUploadServiceImpl uploadService;

    @BeforeEach
    void setUp() {
        OntologyUploadServiceFixture fixture = new OntologyUploadServiceFixture().withMockedConceptGate();
        ontologyMetadataMapper = fixture.ontologyMetadataMapper();
        ontologyMetadataRepository = fixture.ontologyMetadataRepository();
        conceptMetadataRepository = fixture.conceptMetadataRepository();
        validationClient = fixture.validationClient();
        jenaTDB2Repository = fixture.jenaTDB2Repository();
        deviationChecker = fixture.publishedResourceUtil();
        uploadService = fixture.build();
    }

    private MultipartFile createTurtleFile(String content) throws IOException {
        MultipartFile file = mock(MultipartFile.class);
        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn((long) content.length());
        when(file.getOriginalFilename()).thenReturn("test-ontology.ttl");
        when(file.getInputStream()).thenAnswer(inv -> new java.io.ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
        return file;
    }

    @Test
    void uploadFromFile_tdb2SaveFails_shouldThrowWithoutMetadata() throws IOException {
        String ttl = "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n<https://example.com/ontology> a owl:Ontology ; <http://www.w3.org/2004/02/skos/core#prefLabel> \"Slovník\"@cs .";
        MultipartFile file = createTurtleFile(ttl);

        when(ontologyMetadataRepository.findBySlug(anyString())).thenReturn(Optional.empty());
        when(deviationChecker.checkPublishedResourcesInNKD(any(), any(), any())).thenReturn(Collections.emptyList());
        doThrow(new RuntimeException("TDB2 connection failed"))
                .when(jenaTDB2Repository).putOntologyModel(anyString(), any());

        OntologyUploadException thrown = assertThatExceptionOfType(OntologyUploadRdfStoreException.class)
                .isThrownBy(() -> uploadService.uploadFromFile(file, "user1", NormalizeMode.NORMALIZE_ALL, null))
                .actual();

        assertThat(thrown).hasMessageContaining("TDB2 connection failed");
        // Metadata repository should not have been called
        verify(ontologyMetadataRepository, never()).save(any());
    }

    @Test
    void uploadFromFile_metadataSaveFails_shouldCleanupTDB2() throws IOException {
        String ttl = "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n<https://example.com/ontology> a owl:Ontology ; <http://www.w3.org/2004/02/skos/core#prefLabel> \"Slovník\"@cs .";
        MultipartFile file = createTurtleFile(ttl);

        when(ontologyMetadataRepository.findBySlug(anyString())).thenReturn(Optional.empty());
        when(deviationChecker.checkPublishedResourcesInNKD(any(), any(), any())).thenReturn(Collections.emptyList());
        // TDB2 save succeeds
        doNothing().when(jenaTDB2Repository).putOntologyModel(anyString(), any());
        // Metadata save fails
        when(ontologyMetadataRepository.save(any())).thenThrow(new RuntimeException("DB constraint violation"));

        OntologyUploadException thrown = assertThatExceptionOfType(OntologyUploadMetadataException.class)
                .isThrownBy(() -> uploadService.uploadFromFile(file, "user1", NormalizeMode.NORMALIZE_ALL, null))
                .actual();

        // TDB2 should be cleaned up
        verify(jenaTDB2Repository).deleteGraph(anyString());
        assertThat(thrown).hasMessageContaining("DB constraint violation");
    }

    @Test
    void uploadFromFile_tdb2CleanupAlsoFails_shouldStillThrowOriginalException() throws IOException {
        String ttl = "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n<https://example.com/ontology> a owl:Ontology ; <http://www.w3.org/2004/02/skos/core#prefLabel> \"Slovník\"@cs .";
        MultipartFile file = createTurtleFile(ttl);

        when(ontologyMetadataRepository.findBySlug(anyString())).thenReturn(Optional.empty());
        when(deviationChecker.checkPublishedResourcesInNKD(any(), any(), any())).thenReturn(Collections.emptyList());
        doNothing().when(jenaTDB2Repository).putOntologyModel(anyString(), any());
        when(ontologyMetadataRepository.save(any())).thenThrow(new RuntimeException("DB failure"));
        // TDB2 cleanup also fails
        doThrow(new RuntimeException("TDB2 cleanup failed"))
                .when(jenaTDB2Repository).deleteGraph(anyString());

        OntologyUploadException thrown = assertThatExceptionOfType(OntologyUploadMetadataException.class)
                .isThrownBy(() -> uploadService.uploadFromFile(file, "user1", NormalizeMode.NORMALIZE_ALL, null))
                .actual();

        // Original exception should still propagate
        assertThat(thrown).hasMessageContaining("DB failure");
        verify(jenaTDB2Repository).deleteGraph(anyString());
    }

    @Test
    void uploadFromFile_conceptMetadataExtractionFails_shouldCleanupTDB2() throws IOException {
        // One owned concept, so the concept rows are really written and their save is what fails.
        String ttl = """
                @prefix owl: <http://www.w3.org/2002/07/owl#> .
                @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
                @prefix ofn: <https://slovník.gov.cz/generický/datový-slovník-ofn-slovníků/pojem/> .
                <https://example.com/ontology> a owl:Ontology, skos:ConceptScheme ; skos:prefLabel "Slovník"@cs .
                <https://example.com/ontology/pojem/osoba> a ofn:pojem, owl:Class ;
                    skos:inScheme <https://example.com/ontology> .
                """;
        MultipartFile file = createTurtleFile(ttl);

        OntologyMetadataEntity savedEntity = new OntologyMetadataEntity();
        savedEntity.setId(1L);
        savedEntity.setSlug("test-ontology");
        savedEntity.setGraphName("https://example.com/ontology");

        when(ontologyMetadataRepository.findBySlug(anyString())).thenReturn(Optional.empty());
        when(deviationChecker.checkPublishedResourcesInNKD(any(), any(), any())).thenReturn(Collections.emptyList());
        doNothing().when(jenaTDB2Repository).putOntologyModel(anyString(), any());
        when(ontologyMetadataRepository.save(any())).thenReturn(savedEntity);
        when(ontologyMetadataRepository.findById(1L)).thenReturn(Optional.of(savedEntity));
        doThrow(new RuntimeException("Concept extraction error"))
                .when(conceptMetadataRepository).saveAll(any());

        OntologyUploadException thrown = assertThatExceptionOfType(OntologyUploadMetadataException.class)
                .isThrownBy(() -> uploadService.uploadFromFile(file, "user1", NormalizeMode.NORMALIZE_ALL, null))
                .actual();

        assertThat(thrown).as(thrown.getMessage()).hasMessageContaining("Concept extraction error");
        verify(jenaTDB2Repository).deleteGraph("https://example.com/ontology");
    }

    @Test
    void uploadFromFile_malformedTurtle_shouldThrowParseExceptionWithParserMessage() throws IOException {
        MultipartFile file = createTurtleFile("<https://example.com/ontology> a undeclared:Ontology .");

        OntologyUploadParseException thrown = assertThatExceptionOfType(OntologyUploadParseException.class)
                .isThrownBy(() -> uploadService.uploadFromFile(file, "user1", NormalizeMode.NORMALIZE_ALL, null))
                .actual();

        assertThat(thrown).as(thrown.getMessage()).hasMessageContaining("undeclared");
        verifyNoInteractions(jenaTDB2Repository);
    }

    @Test
    void uploadFromFile_noOntologyIri_shouldThrowMissingIriException() throws IOException {
        MultipartFile file = createTurtleFile("@prefix owl: <http://www.w3.org/2002/07/owl#> .");

        assertThatThrownBy(() -> uploadService.uploadFromFile(file, "user1", NormalizeMode.NORMALIZE_ALL, null))
                .isInstanceOf(OntologyUploadMissingIriException.class);

        verifyNoInteractions(jenaTDB2Repository);
    }

    @Test
    void uploadFromFile_fileOverLimit_shouldThrowFileTooLargeException() throws IOException {
        // Rejected on size alone, before the file is read.
        MultipartFile file = mock(MultipartFile.class);
        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn(11L * 1024 * 1024);

        assertThatThrownBy(() -> uploadService.uploadFromFile(file, "user1", NormalizeMode.NORMALIZE_ALL, null))
                .isInstanceOf(OntologyUploadFileTooLargeException.class);

        verifyNoInteractions(jenaTDB2Repository);
    }

    @Test
    void uploadFromFile_slugTaken_shouldThrowAlreadyExistsBeforeAnyWrite() throws IOException {
        String ttl = "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n<https://example.com/ontology> a owl:Ontology ; <http://www.w3.org/2004/02/skos/core#prefLabel> \"Slovník\"@cs .";
        MultipartFile file = createTurtleFile(ttl);

        when(ontologyMetadataRepository.findBySlug(anyString())).thenReturn(Optional.of(new OntologyMetadataEntity()));

        OntologyAlreadyExistsException thrown = assertThatExceptionOfType(OntologyAlreadyExistsException.class)
                .isThrownBy(() -> uploadService.uploadFromFile(file, "user1", NormalizeMode.NORMALIZE_ALL, null))
                .actual();

        assertThat(thrown).hasMessageContaining("https://example.com/ontology");
        verifyNoInteractions(jenaTDB2Repository);
        verify(ontologyMetadataRepository, never()).save(any());
    }
}
