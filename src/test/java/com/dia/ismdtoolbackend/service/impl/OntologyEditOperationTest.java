package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.outbox.GraphWriteLock;
import com.dia.ismdtoolbackend.outbox.OutboxEntryRepository;
import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.RdfDataMissingException;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.OfnConformanceException;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.controller.dto.OntologySummaryDto;
import com.dia.ismdtoolbackend.ofn.ConformanceIssue;
import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.ofn.OfnWriteGate;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;


import java.util.List;
import java.util.Optional;

import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.GRAPH;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.ONTOLOGY_ID;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.concept;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.nonEmptyModel;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.ontologyEntity;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Editing a vocabulary in place: its IRI, graph and slug stay. */
@ExtendWith(MockitoExtension.class)
class OntologyEditOperationTest {

    private OntologyMetadataRepository ontologyMetadataRepository;
    private ConceptMetadataRepository conceptMetadataRepository;
    private JenaTDB2Repository jenaTDB2Repository;
    private OntologyEditor ontologyEditor;
    private MetadataTouchService metadataTouchService;
    private OutboxEntryRepository outboxRepository;

    private final GraphWriteLock graphWriteLock = mock(GraphWriteLock.class);
    private OfnWriteGate ofnWriteGate;
    private OntologyEditOperation operation;


    private final OntologyEditModel editModel = new OntologyEditModel();
    private Model graph;

    @BeforeEach
    void setUp() {
        // The editor is a mock, so the gate is too; OfnSafetyNet.RealGate runs the real one.
        ofnWriteGate = mock(OfnWriteGate.class);
        OntologyServiceFixture fixture = new OntologyServiceFixture().ofnWriteGate(ofnWriteGate)
                .graphWriteLock(graphWriteLock);
        ontologyMetadataRepository = fixture.ontologyMetadataRepository();
        conceptMetadataRepository = fixture.conceptMetadataRepository();
        jenaTDB2Repository = fixture.jenaTDB2Repository();
        ontologyEditor = fixture.ontologyEditor();
        metadataTouchService = fixture.metadataTouchService();
        outboxRepository = fixture.outboxRepository();
        operation = fixture.editOperation();
        graph = nonEmptyModel();
    }

    private void givenAStoredVocabulary() {
        when(ontologyMetadataRepository.findById(ONTOLOGY_ID)).thenReturn(Optional.of(ontologyEntity()));
        when(jenaTDB2Repository.fetchGraph(GRAPH)).thenReturn(graph);
    }

    @Test
    void savesTheGraphInPlace_andTouchesUpdatedAt() {
        givenAStoredVocabulary();
        when(conceptMetadataRepository.countByGraphName(GRAPH)).thenReturn(4L);

        OntologySummaryDto result = operation.editOntology(ONTOLOGY_ID, editModel);

        assertThat(result.getGraphName()).isEqualTo(GRAPH);
        assertThat(result.getConceptCount()).isEqualTo(4);
        verify(jenaTDB2Repository).saveOntologyModel(GRAPH, graph);
        verify(jenaTDB2Repository, never()).deleteGraph(anyString());
        verify(ontologyMetadataRepository, never()).save(any());
        verify(metadataTouchService).touchOntology(any(OntologyMetadataEntity.class));
    }

    /** The whole graph is replaced, so a concept write applied after the read would be lost. */
    @Test
    void claimsTheGraphAndChecksForQueuedWritesBeforeReadingIt() {
        givenAStoredVocabulary();

        operation.editOntology(ONTOLOGY_ID, editModel);

        var order = org.mockito.Mockito.inOrder(graphWriteLock, outboxRepository, jenaTDB2Repository);
        order.verify(graphWriteLock).claimUntilCompletion(GRAPH);
        order.verify(outboxRepository).existsEarlierUnappliedForGraph(GRAPH, Long.MAX_VALUE);
        order.verify(jenaTDB2Repository).fetchGraph(GRAPH);
    }

    @Nested
    class OfnSafetyNet {

        @Test
        void checksTheEditedVocabularyBeforeSavingIt() {
            givenAStoredVocabulary();

            operation.editOntology(ONTOLOGY_ID, editModel);

            var order = org.mockito.Mockito.inOrder(ofnWriteGate, jenaTDB2Repository);
            order.verify(ofnWriteGate).requireWritableVocabulary(graph, GRAPH);
            order.verify(jenaTDB2Repository).saveOntologyModel(GRAPH, graph);
        }

        @Test
        void aRefusedEditSavesNothing() {
            givenAStoredVocabulary();
            OfnConformanceException refusal = new OfnConformanceException(OfnConformanceException.Context.WRITE,
                    GRAPH, List.of(new ConformanceIssue(ConformanceIssue.Kind.VOCABULARY_INVALID, GRAPH,
                    "", "typ")));
            doThrow(refusal).when(ofnWriteGate).requireWritableVocabulary(any(Model.class), anyString());

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel)).isSameAs(refusal);
            verify(jenaTDB2Repository, never()).saveOntologyModel(anyString(), any(Model.class));
            verify(jenaTDB2Repository, never()).deleteGraph(anyString());
            verify(metadataTouchService, never()).touchOntology(any());
        }

        /** The real gate on an OFN-shaped vocabulary: what the edit leaves in the model decides. */
        @Nested
        class RealGate {

            private Resource vocabulary;

            @BeforeEach
            void useTheRealGateOnAnOfnVocabulary() {
                operation = new OntologyServiceFixture()
                        .ontologyMetadataRepository(ontologyMetadataRepository)
                        .conceptMetadataRepository(conceptMetadataRepository)
                        .jenaTDB2Repository(jenaTDB2Repository)
                        .ontologyEditor(ontologyEditor)
                        .metadataTouchService(metadataTouchService)
                        .editOperation();
                graph = ModelFactory.createDefaultModel();
                vocabulary = graph.createResource(GRAPH)
                        .addProperty(RDF.type, graph.createResource(OfnIris.SLOVNIK))
                        .addProperty(RDF.type, graph.createResource(OfnIris.CONCEPT_SCHEME))
                        .addProperty(RDF.type, graph.createResource(OfnIris.ONTOLOGY))
                        .addProperty(SKOS.prefLabel, "Slovník", "cs");
            }

            @Test
            void savesAnOfnVocabulary() {
                givenAStoredVocabulary();

                operation.editOntology(ONTOLOGY_ID, editModel);

                verify(jenaTDB2Repository).saveOntologyModel(GRAPH, graph);
            }

            @Test
            void refusesAVocabularyWithATripleOutsideOfn() {
                vocabulary.addProperty(RDFS.label, "x");
                givenAStoredVocabulary();

                assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                        .isInstanceOf(OfnConformanceException.class);
                verify(jenaTDB2Repository, never()).saveOntologyModel(anyString(), any(Model.class));
            }
        }
    }

    @Nested
    class Rejected {

        @Test
        void nullRequest() {
            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, null))
                    .isInstanceOf(OntologyInputException.class)
                    .hasMessageContaining("prázdná");
        }

        @Test
        void unknownOntology() {
            when(ontologyMetadataRepository.findById(ONTOLOGY_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                    .isInstanceOf(OntologyNotFoundException.class)
                    .hasMessage("Slovník s ID " + ONTOLOGY_ID + " nebyl nalezen.");
        }

        @Test
        void emptyGraph() {
            when(ontologyMetadataRepository.findById(ONTOLOGY_ID)).thenReturn(Optional.of(ontologyEntity()));
            when(jenaTDB2Repository.fetchGraph(GRAPH)).thenReturn(ModelFactory.createDefaultModel());

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                    .isInstanceOf(RdfDataMissingException.class)
                    .hasMessageContaining(GRAPH);
            verify(jenaTDB2Repository, never()).saveOntologyModel(anyString(), any(Model.class));
        }
    }
}
