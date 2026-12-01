package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.enums.ConceptSourceTag;
import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.exception.OfnConformanceException;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.models.concept.ConceptMetadataModel;
import com.dia.ismdtoolbackend.ofn.ConformanceIssue;
import com.dia.ismdtoolbackend.ofn.OfnWriteGate;
import com.dia.ismdtoolbackend.outbox.OutboxRelayTrigger;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import com.dia.ismdtoolbackend.utility.creator.ConceptCreator;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InOrder;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.dia.ismdtoolbackend.service.impl.ConceptServiceTestData.CONCEPT_ID;
import static com.dia.ismdtoolbackend.service.impl.ConceptServiceTestData.CONCEPT_IRI;
import static com.dia.ismdtoolbackend.service.impl.ConceptServiceTestData.CONCEPT_NAME;
import static com.dia.ismdtoolbackend.service.impl.ConceptServiceTestData.GRAPH_NAME;
import static com.dia.ismdtoolbackend.service.impl.ConceptServiceTestData.USER_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ConceptCreateOperationTest {

    private ConceptMetadataRepository conceptMetadataRepository;
    private OntologyMetadataRepository ontologyMetadataRepository;
    private ConceptCreator conceptCreator;
    private JenaTDB2Repository jenaTDB2Repository;
    private OutboxWriter outboxWriter;
    private OutboxRelayTrigger outboxRelayTrigger;
    private OfnWriteGate ofnWriteGate;
    private com.dia.ismdtoolbackend.client.NkdSparqlClient nkdSparqlClient;
    private ConceptCreateOperation operation;

    @Captor private ArgumentCaptor<Set<Statement>> addedCaptor;
    @Captor private ArgumentCaptor<ConceptMetadataEntity> savedCaptor;

    private ConceptMetadataEntity savedConcept;
    private Model createdModel;
    private Resource createdResource;
    private ClassConceptModel createModel;

    @BeforeEach
    void setUp() {
        // The creator is a mock, so the gate is too; ConceptCreateOfnSafetyNetTest runs the real pair.
        ofnWriteGate = mock(OfnWriteGate.class);
        ConceptServiceFixture fixture = new ConceptServiceFixture().ofnWriteGate(ofnWriteGate);
        conceptMetadataRepository = fixture.conceptMetadataRepository();
        ontologyMetadataRepository = fixture.ontologyMetadataRepository();
        conceptCreator = fixture.conceptCreator();
        jenaTDB2Repository = fixture.jenaTDB2Repository();
        outboxWriter = fixture.outboxWriter();
        outboxRelayTrigger = fixture.outboxRelayTrigger();
        nkdSparqlClient = fixture.nkdSparqlClient();
        operation = fixture.buildCreateOperation();

        savedConcept = ConceptServiceTestData.concept();
        createdModel = ModelFactory.createDefaultModel();
        createdResource = createdModel.createResource(CONCEPT_IRI);
        createModel = ConceptServiceTestData.createModel();
    }

    /** The creator builds the concept, its IRI is free and the vocabulary exists. */
    private void givenCreatableConcept() {
        when(conceptCreator.createSingleConcept(createModel)).thenReturn(createdResource);
        when(conceptMetadataRepository.findByConceptIri(CONCEPT_IRI)).thenReturn(Optional.empty());
        when(ontologyMetadataRepository.findByGraphName(GRAPH_NAME))
                .thenReturn(Optional.of(ConceptServiceTestData.ontology()));
    }

    @Nested
    class Success {

        @Test
        void returnsTheSavedRowMapped() {
            givenCreatableConcept();
            when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class))).thenReturn(savedConcept);

            ConceptMetadataModel result = operation.createConcept(createModel, USER_ID);

            assertThat(result.getId()).isEqualTo(CONCEPT_ID);
            assertThat(result.getConceptIri()).isEqualTo(CONCEPT_IRI);
            assertThat(result.getConceptName()).isEqualTo(CONCEPT_NAME);
            assertThat(result.getUser().getUserId()).isEqualTo(USER_ID);
            assertThat(result.getSourceTag()).isEqualTo(ConceptSourceTag.DRAFT);
        }

        @Test
        void savesMetadataBuiltFromTheModel() {
            givenCreatableConcept();
            when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class))).thenReturn(savedConcept);

            operation.createConcept(createModel, USER_ID);

            verify(conceptMetadataRepository).save(savedCaptor.capture());
            ConceptMetadataEntity saved = savedCaptor.getValue();
            assertThat(saved.getConceptName()).isEqualTo(CONCEPT_NAME);
            assertThat(saved.getConceptType()).isEqualTo(ConceptType.TRIDA);
            assertThat(saved.getConceptIri()).isEqualTo(CONCEPT_IRI);
            assertThat(saved.getGraphName()).isEqualTo(GRAPH_NAME);
            assertThat(saved.getUserId()).isEqualTo(USER_ID);
            assertThat(saved.getIsPublished()).isFalse();
        }

        @Test
        void enqueuesTheConceptTriplesAndNudgesWithoutWritingTdb2() {
            createdResource.addProperty(SKOS.prefLabel, "C");
            Statement label = createdResource.getProperty(SKOS.prefLabel);
            givenCreatableConcept();
            when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class))).thenReturn(savedConcept);

            operation.createConcept(createModel, USER_ID);

            verify(outboxWriter).enqueueUpsert(eq(GRAPH_NAME), eq(CONCEPT_IRI), eq(Set.of()), addedCaptor.capture());
            assertThat(addedCaptor.getValue()).containsExactly(label);
            verify(outboxRelayTrigger).nudgeAfterCommit();
            // Only the collision read; the triples reach TDB2 through the outbox.
            verify(jenaTDB2Repository).conceptFoundInGraph(CONCEPT_IRI, GRAPH_NAME);
            verifyNoMoreInteractions(jenaTDB2Repository);
        }

        @Test
        void acceptsAnEliLegalSource() {
            createModel.setDefiningLegalSource(List.of(
                    "https://opendata.eselpoint.gov.cz/esel-esb/eli/cz/sb/2006/187"));
            givenCreatableConcept();
            when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class))).thenReturn(savedConcept);

            assertThat(operation.createConcept(createModel, USER_ID)).isNotNull();
            verify(conceptCreator).createSingleConcept(createModel);
        }

        @Test
        void stripsTrailingSlashFromIrisBeforeCreating() {
            createModel.setExactMatch(List.of("https://example.org/pojem/osoba/"));
            when(conceptCreator.createSingleConcept(createModel)).thenReturn(createdResource);
            when(conceptMetadataRepository.findByConceptIri(CONCEPT_IRI)).thenReturn(Optional.of(savedConcept));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class);

            assertThat(createModel.getExactMatch()).containsExactly("https://example.org/pojem/osoba");
        }
    }

    @Nested
    class Validation {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = "  ")
        void rejectsAMissingUserId(String userId) {
            assertThatThrownBy(() -> operation.createConcept(createModel, userId))
                    .isInstanceOf(OntologyInputException.class)
                    .hasMessageContaining("povinné");
            verify(conceptCreator, never()).createSingleConcept(any());
        }

        @Test
        void rejectsAMissingName() {
            createModel.setNameModel(new NameModel());

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessageContaining("Název pojmu je povinný");
            verify(conceptCreator, never()).createSingleConcept(any());
        }

        @Test
        void rejectsANameWithoutCzech() {
            createModel.setNameModel(Texts.name("en", "name"));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessageContaining("českou variantu");
        }

        @Test
        void rejectsADescriptionWithoutCzech() {
            createModel.setDescriptionModel(Texts.description("en", "English only"));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessageContaining("Popis pojmu");
        }

        @Test
        void rejectsADefinitionWithoutCzech() {
            createModel.setDefinitionModel(Texts.definition("en", "English only"));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessageContaining("Definice pojmu");
        }

        @Test
        void rejectsANonEliLegalSourceAndCreatesNothing() {
            createModel.setDefiningLegalSource(List.of("http://example.org/not-eli"));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessageContaining("definingLegalSource")
                    .hasMessageContaining("http://example.org/not-eli");
            verify(conceptCreator, never()).createSingleConcept(any());
            verifyNoInteractions(outboxWriter);
            verify(conceptMetadataRepository, never()).save(any());
        }

        @Test
        void rejectsANonEliPrivacyProvision() {
            createModel.setIsPublic(false);
            createModel.setPrivacyProvisions(List.of("http://example.org/not-eli"));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessageContaining("privacyProvisions");
            verify(conceptCreator, never()).createSingleConcept(any());
        }

        @Test
        void rejectsAnIriAnotherConceptHolds() {
            when(conceptCreator.createSingleConcept(createModel)).thenReturn(createdResource);
            when(conceptMetadataRepository.findByConceptIri(CONCEPT_IRI)).thenReturn(Optional.of(savedConcept));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class);
            verifyNoInteractions(outboxWriter);
            verify(conceptMetadataRepository, never()).save(any());
        }

        @Test
        void rejectsAnIriWhoseTriplesTheGraphAlreadyHolds() {
            when(conceptCreator.createSingleConcept(createModel)).thenReturn(createdResource);
            when(conceptMetadataRepository.findByConceptIri(CONCEPT_IRI)).thenReturn(Optional.empty());
            when(jenaTDB2Repository.conceptFoundInGraph(CONCEPT_IRI, GRAPH_NAME)).thenReturn(true);

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessageContaining(CONCEPT_IRI);
            verifyNoInteractions(outboxWriter, ofnWriteGate);
            verify(conceptMetadataRepository, never()).save(any());
        }

        @Test
        void rejectsAnIriOutsideTheVocabularyNamespace() {
            String foreignIri = "https://slovník.gov.cz/jiný/pojem/x";
            when(conceptCreator.createSingleConcept(createModel))
                    .thenReturn(createdModel.createResource(foreignIri));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessageContaining("neleží ve jmenném prostoru");
            verifyNoInteractions(outboxWriter, ofnWriteGate);
            verify(conceptMetadataRepository, never()).save(any());
        }
    }

    @Nested
    class OfnSafetyNet {

        @Test
        void checksTheCreatedConceptBeforeQueueingIt() {
            givenCreatableConcept();
            when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class))).thenReturn(savedConcept);

            operation.createConcept(createModel, USER_ID);

            InOrder order = inOrder(ofnWriteGate, outboxWriter);
            order.verify(ofnWriteGate).requireWritableConcepts(createdModel, GRAPH_NAME, List.of(CONCEPT_IRI));
            order.verify(outboxWriter).enqueueUpsert(eq(GRAPH_NAME), eq(CONCEPT_IRI), anySet(), anySet());
        }

        @Test
        void aRefusedConceptIsNeitherQueuedNorSaved() {
            when(conceptCreator.createSingleConcept(createModel)).thenReturn(createdResource);
            when(conceptMetadataRepository.findByConceptIri(CONCEPT_IRI)).thenReturn(Optional.empty());
            OfnConformanceException refusal = new OfnConformanceException(OfnConformanceException.Context.WRITE,
                    GRAPH_NAME, List.of(new ConformanceIssue(ConformanceIssue.Kind.CONCEPT_EXCLUDED, CONCEPT_IRI,
                    "pojmy[0]", "no OWL kind")));
            doThrow(refusal).when(ofnWriteGate).requireWritableConcepts(any(Model.class), anyString(), anyCollection());

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID)).isSameAs(refusal);
            verifyNoInteractions(outboxWriter, outboxRelayTrigger);
            verify(conceptMetadataRepository, never()).save(any());
        }
    }

    @Nested
    class Failures {

        @Test
        void rejectsAnUnknownVocabularyAsNotFound() {
            givenCreatableConcept();
            when(ontologyMetadataRepository.findByGraphName(GRAPH_NAME)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isExactlyInstanceOf(OntologyNotFoundException.class)
                    .hasMessage("Slovník s názvem " + GRAPH_NAME + " nebyl nalezen.");
            verify(conceptMetadataRepository, never()).save(any(ConceptMetadataEntity.class));
        }

        @Test
        void keepsAnInputErrorFromTheCreatorUnwrapped() {
            OntologyInputException invalid = new OntologyInputException("Neplatné IRI číselníku: x");
            when(conceptCreator.createSingleConcept(createModel)).thenThrow(invalid);

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID)).isSameAs(invalid);
            verifyNoInteractions(outboxWriter);
        }

        @Test
        void wrapsACreatorFailure() {
            when(conceptCreator.createSingleConcept(createModel)).thenThrow(new RuntimeException("Creator error"));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(OntologyProcessingException.class)
                    .hasMessageContaining("Nepodařilo se transformovat pojem");
            verifyNoInteractions(outboxWriter);
        }

        @Test
        void reportsASaveFailureWithoutNudging() {
            givenCreatableConcept();
            when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class)))
                    .thenThrow(new RuntimeException("DB error"));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(OntologyProcessingException.class)
                    .hasMessage("Nepodařilo se uložit metadata pojmu.");
            // The outbox row rolls back with the transaction.
            verify(outboxRelayTrigger, never()).nudgeAfterCommit();
            // Only the collision read; the triples reach TDB2 through the outbox.
            verify(jenaTDB2Repository).conceptFoundInGraph(CONCEPT_IRI, GRAPH_NAME);
            verifyNoMoreInteractions(jenaTDB2Repository);
        }

        /** The IRI is free at the check but a concurrent create inserts it first: the same 400 as the check. */
        @Test
        void aLostInsertRaceIsTheSameConflictAsTheCheck() {
            givenCreatableConcept();
            when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class)))
                    .thenThrow(new org.springframework.dao.DuplicateKeyException("uk_concept_iri"));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(com.dia.ismdtoolbackend.exception.ConceptValidationException.class)
                    .hasMessage("IRI " + CONCEPT_IRI + " již používá jiný pojem. Zvolte jiný název.");
            verify(outboxRelayTrigger, never()).nudgeAfterCommit();
        }

        @Test
        void anotherConstraintIsNotReportedAsADuplicate() {
            givenCreatableConcept();
            when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class)))
                    .thenThrow(new org.springframework.dao.DataIntegrityViolationException("not null"));

            assertThatThrownBy(() -> operation.createConcept(createModel, USER_ID))
                    .isInstanceOf(OntologyProcessingException.class)
                    .hasMessage("Nepodařilo se uložit metadata pojmu.");
        }
    }

    /** The create half of the NKD domain/range rule (edit and upload enforce the same). */
    @Nested
    class NkdDomainRange {

        private static final String NKD_CLASS = "https://slovník.gov.cz/generický/veřejný-sektor/pojem/adresa";
        private static final String NKD_PROPERTY = "https://slovník.gov.cz/generický/veřejný-sektor/pojem/má-název";
        private static final String OWN_CLASS = GRAPH_NAME + "/pojem/own-class";

        /** The creator returns {@code model}'s concept carrying the given domain/range triples. */
        private void givenCreatable(com.dia.ismdtoolbackend.models.concept.ConceptCreateModel model,
                                    String domain, String range) {
            model.setOntologyGraphName(GRAPH_NAME);
            model.setNamespace(GRAPH_NAME);
            if (domain != null) {
                createdResource.addProperty(org.apache.jena.vocabulary.RDFS.domain, createdModel.createResource(domain));
            }
            if (range != null) {
                createdResource.addProperty(org.apache.jena.vocabulary.RDFS.range, createdModel.createResource(range));
            }
            when(conceptCreator.createSingleConcept(model)).thenReturn(createdResource);
            when(conceptMetadataRepository.findByConceptIri(CONCEPT_IRI)).thenReturn(Optional.empty());
        }

        private void givenSaves() {
            when(ontologyMetadataRepository.findByGraphName(GRAPH_NAME))
                    .thenReturn(Optional.of(ConceptServiceTestData.ontology()));
            when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class))).thenReturn(savedConcept);
        }

        @Test
        void rejectsADomainOnAPublishedNkdConcept_andWritesNothing() {
            var model = com.dia.ismdtoolbackend.testsupport.fixtures.ConceptModels.vlastnost(CONCEPT_NAME,
                    m -> m.setDomain(NKD_CLASS));
            givenCreatable(model, NKD_CLASS, null);
            when(nkdSparqlClient.findPublishedAmong(List.of(NKD_CLASS))).thenReturn(Optional.of(Set.of(NKD_CLASS)));

            assertThatThrownBy(() -> operation.createConcept(model, USER_ID))
                    .isInstanceOf(com.dia.ismdtoolbackend.exception.OntologyValidationException.class)
                    .hasMessageContaining(NKD_CLASS);
            verify(conceptMetadataRepository, never()).save(any());
            verifyNoInteractions(outboxWriter);
        }

        @Test
        void allowsADomainNkdDoesNotPublish() {
            var model = com.dia.ismdtoolbackend.testsupport.fixtures.ConceptModels.vlastnost(CONCEPT_NAME,
                    m -> m.setDomain(NKD_CLASS));
            givenCreatable(model, NKD_CLASS, null);
            givenSaves();
            when(nkdSparqlClient.findPublishedAmong(List.of(NKD_CLASS))).thenReturn(Optional.of(Set.of()));

            assertThat(operation.createConcept(model, USER_ID).getId()).isEqualTo(CONCEPT_ID);
        }

        /** Fail-open: NKD not answering never blocks a create. */
        @Test
        void allowsTheCreateWhenNkdDoesNotAnswer() {
            var model = com.dia.ismdtoolbackend.testsupport.fixtures.ConceptModels.vlastnost(CONCEPT_NAME,
                    m -> m.setDomain(NKD_CLASS));
            givenCreatable(model, NKD_CLASS, null);
            givenSaves();
            when(nkdSparqlClient.findPublishedAmong(List.of(NKD_CLASS))).thenReturn(Optional.empty());

            assertThat(operation.createConcept(model, USER_ID).getId()).isEqualTo(CONCEPT_ID);
        }

        /** Diagram: own class → new Vztah → NKD class. A Vztah range is a link, not a rejection. */
        @Test
        void relationshipRangeOnAPublishedNkdClassIsAllowed() {
            var model = com.dia.ismdtoolbackend.testsupport.fixtures.ConceptModels.vztah(CONCEPT_NAME, m -> {
                m.setDomain(OWN_CLASS);
                m.setRange(NKD_CLASS);
            });
            givenCreatable(model, OWN_CLASS, NKD_CLASS);
            givenSaves();

            assertThat(operation.createConcept(model, USER_ID).getId()).isEqualTo(CONCEPT_ID);
            verify(nkdSparqlClient, never()).findPublishedAmong(org.mockito.ArgumentMatchers.anyList());
        }

        @Test
        void exemptsAWorkingCopyInTheOwnGraph() {
            var model = com.dia.ismdtoolbackend.testsupport.fixtures.ConceptModels.vlastnost(CONCEPT_NAME,
                    m -> m.setDomain(NKD_CLASS));
            givenCreatable(model, NKD_CLASS, null);
            givenSaves();
            ConceptMetadataEntity workingCopy = new ConceptMetadataEntity();
            workingCopy.setConceptIri(NKD_CLASS);
            when(conceptMetadataRepository.findByGraphNameAndConceptIriIn(GRAPH_NAME, List.of(NKD_CLASS)))
                    .thenReturn(List.of(workingCopy));

            assertThat(operation.createConcept(model, USER_ID).getId()).isEqualTo(CONCEPT_ID);
            verify(nkdSparqlClient, never()).findPublishedAmong(org.mockito.ArgumentMatchers.anyList());
        }

        /** Before the transaction: one publication check over domain and range only, no concept fetches. */
        @Test
        void prefetchAsksAboutEveryLinkTarget_andFetchesOnlyPublishedOnes() {
            var model = com.dia.ismdtoolbackend.testsupport.fixtures.ConceptModels.vlastnost(CONCEPT_NAME, m -> {
                m.setOntologyGraphName(GRAPH_NAME);
                m.setDomain(NKD_CLASS);
                m.setSuperProperty(List.of(NKD_PROPERTY));
            });
            when(nkdSparqlClient.findPublishedAmong(org.mockito.ArgumentMatchers.anyList()))
                    .thenReturn(Optional.of(Set.of(NKD_PROPERTY)));
            when(nkdSparqlClient.fetchPublishedConceptsWithRaw(List.of(NKD_PROPERTY))).thenReturn(java.util.Map.of());

            operation.prefetchNkd(model);

            verify(nkdSparqlClient).findPublishedAmong(org.mockito.ArgumentMatchers.argThat(asked ->
                    asked.size() == 2 && asked.containsAll(List.of(NKD_CLASS, NKD_PROPERTY))));
            verify(nkdSparqlClient).fetchPublishedConceptsWithRaw(List.of(NKD_PROPERTY));
            verifyNoMoreInteractions(nkdSparqlClient);
        }

        @Test
        void createWithAPrefetchedAnswerAsksNkdNothing_andStillRejects() {
            var model = com.dia.ismdtoolbackend.testsupport.fixtures.ConceptModels.vlastnost(CONCEPT_NAME,
                    m -> m.setDomain(NKD_CLASS));
            givenCreatable(model, NKD_CLASS, null);
            when(nkdSparqlClient.findPublishedAmong(List.of(NKD_CLASS))).thenReturn(Optional.of(Set.of(NKD_CLASS)));
            var nkd = operation.prefetchNkd(model);
            org.mockito.Mockito.clearInvocations(nkdSparqlClient);

            assertThatThrownBy(() -> operation.createConcept(model, USER_ID, nkd))
                    .isInstanceOf(com.dia.ismdtoolbackend.exception.OntologyValidationException.class);
            verifyNoInteractions(nkdSparqlClient);
        }
    }
}
