package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;

import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import org.springframework.dao.OptimisticLockingFailureException;
import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyAlreadyExistsException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.exception.OntologyUploadInProgressException;
import com.dia.ismdtoolbackend.exception.RdfDataMissingException;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.OfnConformanceException;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.controller.dto.OntologySummaryDto;
import com.dia.ismdtoolbackend.ofn.ConformanceIssue;
import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.ofn.OfnWriteGate;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.DiagramNodeRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Optional;

import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.GRAPH;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.ONTOLOGY_ID;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.concept;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.nonEmptyModel;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.ontologyEntity;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Editing a vocabulary in place, and moving its graph and concept IRIs when its IRI changes. */
@ExtendWith(MockitoExtension.class)
class OntologyEditOperationTest {

    private static final String NEW_GRAPH = "http://example.org/new-ontology";

    private OntologyMetadataRepository ontologyMetadataRepository;
    private ConceptMetadataRepository conceptMetadataRepository;
    private JenaTDB2Repository jenaTDB2Repository;
    private OntologyEditor ontologyEditor;
    private DiagramNodeRepository diagramNodeRepository;
    private MetadataTouchService metadataTouchService;

    private final VocabularyLock vocabularyLock = new VocabularyLock();
    private OfnWriteGate ofnWriteGate;
    private OntologyEditOperation operation;

    @Captor private ArgumentCaptor<OntologyMetadataEntity> ontologyCaptor;
    @Captor private ArgumentCaptor<Iterable<ConceptMetadataEntity>> conceptsCaptor;

    private final OntologyEditModel editModel = new OntologyEditModel();
    private Model graph;

    @BeforeEach
    void setUp() {
        // The editor is a mock, so the gate is too; OfnSafetyNet.RealGate runs the real one.
        ofnWriteGate = mock(OfnWriteGate.class);
        OntologyServiceFixture fixture = new OntologyServiceFixture().ofnWriteGate(ofnWriteGate)
                .vocabularyLock(vocabularyLock);
        ontologyMetadataRepository = fixture.ontologyMetadataRepository();
        conceptMetadataRepository = fixture.conceptMetadataRepository();
        jenaTDB2Repository = fixture.jenaTDB2Repository();
        ontologyEditor = fixture.ontologyEditor();
        diagramNodeRepository = fixture.diagramNodeRepository();
        metadataTouchService = fixture.metadataTouchService();
        operation = fixture.editOperation();
        graph = nonEmptyModel();
    }

    /** The rename binds its graph deletes to the transaction. */
    @BeforeEach
    void beginTransaction() {
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void endTransaction() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    void aNameWithoutLetterOrDigit_isRefused_beforeTheGraphIsRead() {
        OntologyEditModel unusable = new OntologyEditModel();
        unusable.setNameModel(Texts.name("cs", "???"));

        assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, unusable))
                .isInstanceOf(OntologyValidationException.class);
        verify(jenaTDB2Repository, never()).fetchGraph(anyString());
    }

    /** Stubs a stored vocabulary whose editor reports {@code newIri}. */
    private void givenEditResult(String newIri, boolean iriChanged) {
        when(ontologyMetadataRepository.findById(ONTOLOGY_ID)).thenReturn(Optional.of(ontologyEntity()));
        when(jenaTDB2Repository.fetchGraph(GRAPH)).thenReturn(graph);
        when(ontologyMetadataRepository.existsByIdAndGraphName(ONTOLOGY_ID, GRAPH)).thenReturn(true);
        when(ontologyEditor.editOntology(eq(editModel), any(Model.class), anyString(), anyString()))
                .thenReturn(new OntologyEditor.EditResult(newIri, iriChanged));
    }

    @Test
    void sameIri_savesTheGraphInPlace_andTouchesUpdatedAt() {
        givenEditResult(GRAPH, false);
        when(conceptMetadataRepository.countByGraphName(GRAPH)).thenReturn(4L);

        OntologySummaryDto result = operation.editOntology(ONTOLOGY_ID, editModel);

        assertThat(result.getGraphName()).isEqualTo(GRAPH);
        assertThat(result.getConceptCount()).isEqualTo(4);
        verify(jenaTDB2Repository).saveOntologyModel(GRAPH, graph);
        verify(jenaTDB2Repository, never()).deleteGraph(anyString());
        verify(ontologyMetadataRepository, never()).save(any());
        verify(metadataTouchService).touchOntology(any(OntologyMetadataEntity.class));
    }

    @Nested
    class IriChange {

        private boolean deletedWhileClaimed;

        private void complete(int status) {
            TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCompletion(status));
        }

        @Test
        void movesTheGraphAndRewritesTheMetadataRow() {
            givenEditResult(NEW_GRAPH, true);
            when(conceptMetadataRepository.findByOntologyMetadataId(ONTOLOGY_ID)).thenReturn(List.of());
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).then(returnsFirstArg());

            OntologySummaryDto result = operation.editOntology(ONTOLOGY_ID, editModel);

            assertThat(result.getGraphName()).isEqualTo(NEW_GRAPH);
            verify(jenaTDB2Repository).saveOntologyModel(NEW_GRAPH, graph);
            verify(jenaTDB2Repository, never()).deleteGraph(anyString());
            complete(TransactionSynchronization.STATUS_COMMITTED);
            verify(jenaTDB2Repository).deleteGraph(GRAPH);
            verify(jenaTDB2Repository, never()).deleteGraph(NEW_GRAPH);
            verify(ontologyMetadataRepository).save(ontologyCaptor.capture());
            assertThat(ontologyCaptor.getValue().getGraphName()).isEqualTo(NEW_GRAPH);
            verify(conceptMetadataRepository, never()).saveAll(any());
        }

        @Test
        void aRollbackDeletesTheNewGraphAndKeepsTheOld() {
            givenEditResult(NEW_GRAPH, true);
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).then(returnsFirstArg());

            operation.editOntology(ONTOLOGY_ID, editModel);
            complete(TransactionSynchronization.STATUS_ROLLED_BACK);

            verify(jenaTDB2Repository).deleteGraph(NEW_GRAPH);
            verify(jenaTDB2Repository, never()).deleteGraph(GRAPH);
        }

        /** An upload let in before the delete would lose its graph to it. */
        @Test
        void theOldIriStaysClaimedWhileItsGraphIsDeleted() {
            givenEditResult(NEW_GRAPH, true);
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).then(returnsFirstArg());
            doAnswer(call -> {
                assertThatThrownBy(() -> vocabularyLock.claim(GRAPH))
                        .isInstanceOf(OntologyUploadInProgressException.class);
                deletedWhileClaimed = true;
                return null;
            }).when(jenaTDB2Repository).deleteGraph(GRAPH);

            operation.editOntology(ONTOLOGY_ID, editModel);
            complete(TransactionSynchronization.STATUS_COMMITTED);

            assertThat(deletedWhileClaimed).isTrue();
            vocabularyLock.claim(GRAPH).close();
        }

        @Test
        void anUnknownOutcomeKeepsBothGraphs() {
            givenEditResult(NEW_GRAPH, true);
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).then(returnsFirstArg());

            operation.editOntology(ONTOLOGY_ID, editModel);
            complete(TransactionSynchronization.STATUS_UNKNOWN);

            verify(jenaTDB2Repository, never()).deleteGraph(anyString());
        }

        /** The unique graph_name or concept_iri refused the row. */
        @Test
        void anIriTakenMeanwhile_isReportedAsTaken() {
            givenEditResult(NEW_GRAPH, true);
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).then(returnsFirstArg());
            doThrow(new DuplicateKeyException("uq_ontologies_graph_name")).when(ontologyMetadataRepository).flush();

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                    .isInstanceOf(OntologyAlreadyExistsException.class);
            verify(jenaTDB2Repository, never()).saveOntologyModel(anyString(), any());
        }

        @Test
        void movesTheRowsOfConceptsInTheOldNamespace() {
            givenEditResult(NEW_GRAPH, true);
            when(conceptMetadataRepository.findByOntologyMetadataId(ONTOLOGY_ID)).thenReturn(List.of(
                    concept(GRAPH + "/pojem/concept1", "concept1"),
                    concept(GRAPH + "/Vozidlo", "Jiný název"),
                    concept(GRAPH + "-2/pojem/cizí", "cizí")));
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).then(returnsFirstArg());

            OntologySummaryDto result = operation.editOntology(ONTOLOGY_ID, editModel);

            assertThat(result.getGraphName()).isEqualTo(NEW_GRAPH);
            verify(conceptMetadataRepository).saveAll(conceptsCaptor.capture());
            assertThat(conceptsCaptor.getValue())
                    .allSatisfy(concept -> assertThat(concept.getGraphName()).isEqualTo(NEW_GRAPH))
                    .extracting(ConceptMetadataEntity::getConceptIri)
                    .containsExactly(NEW_GRAPH + "/pojem/concept1", NEW_GRAPH + "/Vozidlo", GRAPH + "-2/pojem/cizí");
        }

        /** A canvas holding the moved concepts was saved between the read and the write of its diagram. */
        @Test
        void aDiagramSavedMeanwhile_isReportedAsAConflict() {
            givenEditResult(NEW_GRAPH, true);
            when(conceptMetadataRepository.findByOntologyMetadataId(ONTOLOGY_ID))
                    .thenReturn(List.of(concept(GRAPH + "/pojem/concept1", "concept1")));
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).then(returnsFirstArg());
            doThrow(new OptimisticLockingFailureException("diagram")).when(diagramNodeRepository).flush();

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                    .isInstanceOf(OntologyCreationConflictException.class);
            verify(jenaTDB2Repository, never()).saveOntologyModel(anyString(), any());
        }

        /** The row read before the claim names a graph the vocabulary has left. */
        @Test
        void aVocabularyRenamedMeanwhile_isRefusedBeforeItsGraphIsRead() {
            when(ontologyMetadataRepository.findById(ONTOLOGY_ID)).thenReturn(Optional.of(ontologyEntity()));

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                    .isInstanceOf(OntologyCreationConflictException.class);
            verify(jenaTDB2Repository, never()).fetchGraph(anyString());
        }

        /** Saving a graph replaces it, so another vocabulary's IRI must be refused before any write. */
        @Test
        void anIriAnotherVocabularyHolds_isRefusedBeforeAnyWrite() {
            givenEditResult(NEW_GRAPH, true);
            when(ontologyMetadataRepository.findByGraphName(NEW_GRAPH))
                    .thenReturn(Optional.of(new OntologyMetadataEntity()));

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                    .isInstanceOf(OntologyAlreadyExistsException.class)
                    .hasMessageContaining(NEW_GRAPH);
            verify(jenaTDB2Repository, never()).saveOntologyModel(anyString(), any());
            verify(jenaTDB2Repository, never()).deleteGraph(anyString());
        }

        /** Losing the IRI to a concurrent rename must not touch the winner's graph. */
        @Test
        void aRowRefusedOnFlush_touchesNoGraph() {
            givenEditResult(NEW_GRAPH, true);
            when(conceptMetadataRepository.findByOntologyMetadataId(ONTOLOGY_ID)).thenReturn(List.of());
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).then(returnsFirstArg());
            doThrow(new DataIntegrityViolationException("refused")).when(ontologyMetadataRepository).flush();

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                    .isInstanceOf(OntologyProcessingException.class);
            verify(jenaTDB2Repository, never()).saveOntologyModel(anyString(), any());
            verify(jenaTDB2Repository, never()).deleteGraph(anyString());
        }

        @Test
        void failedSaveOfTheNewGraph_throws() {
            givenEditResult(NEW_GRAPH, true);
            doThrow(new RuntimeException("Save error"))
                    .when(jenaTDB2Repository).saveOntologyModel(eq(NEW_GRAPH), any(Model.class));

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                    .isInstanceOf(OntologyProcessingException.class)
                    .hasMessage("Nepodařilo se uložit nový graf do Fuseki.")
                    .hasRootCauseMessage("Save error");
            // The rows roll back with the transaction.
            verify(jenaTDB2Repository, never()).deleteGraph(anyString());
        }
    }

    @Nested
    class OfnSafetyNet {

        @Test
        void checksTheEditedVocabularyBeforeSavingIt() {
            givenEditResult(GRAPH, false);

            operation.editOntology(ONTOLOGY_ID, editModel);

            var order = org.mockito.Mockito.inOrder(ofnWriteGate, jenaTDB2Repository);
            order.verify(ofnWriteGate).requireWritableVocabulary(graph, GRAPH);
            order.verify(jenaTDB2Repository).saveOntologyModel(GRAPH, graph);
        }

        @Test
        void checksARenamedVocabularyUnderItsNewIri() {
            givenEditResult(NEW_GRAPH, true);
            when(conceptMetadataRepository.findByOntologyMetadataId(ONTOLOGY_ID)).thenReturn(List.of());
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).then(returnsFirstArg());

            operation.editOntology(ONTOLOGY_ID, editModel);

            verify(ofnWriteGate).requireWritableVocabulary(graph, NEW_GRAPH);
        }

        @Test
        void aRefusedEditSavesAndMovesNothing() {
            givenEditResult(NEW_GRAPH, true);
            OfnConformanceException refusal = new OfnConformanceException(OfnConformanceException.Context.WRITE,
                    NEW_GRAPH, List.of(new ConformanceIssue(ConformanceIssue.Kind.VOCABULARY_INVALID, NEW_GRAPH,
                    "", "typ")));
            doThrow(refusal).when(ofnWriteGate).requireWritableVocabulary(any(Model.class), anyString());

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel)).isSameAs(refusal);
            verify(jenaTDB2Repository, never()).saveOntologyModel(anyString(), any(Model.class));
            verify(jenaTDB2Repository, never()).deleteGraph(anyString());
            verify(ontologyMetadataRepository, never()).save(any());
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
                givenEditResult(GRAPH, false);

                operation.editOntology(ONTOLOGY_ID, editModel);

                verify(jenaTDB2Repository).saveOntologyModel(GRAPH, graph);
            }

            @Test
            void refusesAVocabularyWithATripleOutsideOfn() {
                vocabulary.addProperty(RDFS.label, "x");
                givenEditResult(GRAPH, false);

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
            when(ontologyMetadataRepository.existsByIdAndGraphName(ONTOLOGY_ID, GRAPH)).thenReturn(true);
            when(jenaTDB2Repository.fetchGraph(GRAPH)).thenReturn(ModelFactory.createDefaultModel());

            assertThatThrownBy(() -> operation.editOntology(ONTOLOGY_ID, editModel))
                    .isInstanceOf(RdfDataMissingException.class)
                    .hasMessageContaining(GRAPH);
            verify(jenaTDB2Repository, never()).saveOntologyModel(anyString(), any(Model.class));
        }
    }
}
