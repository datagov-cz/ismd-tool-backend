package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.exception.OntologyAlreadyExistsException;
import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.exception.OfnConformanceException;
import com.dia.ismdtoolbackend.ofn.ConformanceIssue;
import com.dia.ismdtoolbackend.ofn.OfnWriteGate;
import java.util.List;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import org.mockito.MockedStatic;
import com.dia.ismdtoolbackend.utility.creator.OntologyModelFactory;
import com.dia.ismdtoolbackend.controller.dto.OntologyIriCheckRequestDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyIriCheckResponseDto;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.DescriptionModel;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.controller.dto.OntologySummaryDto;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import org.apache.jena.rdf.model.Model;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.GRAPH;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.NAMESPACE;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.ONTOLOGY_ID;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.SLUG;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.USER_ID;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.createModel;
import static com.dia.ismdtoolbackend.service.impl.OntologyTestData.ontologyEntity;
import static com.dia.ismdtoolbackend.testsupport.fixtures.Texts.description;
import static com.dia.ismdtoolbackend.testsupport.fixtures.Texts.name;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Creating a vocabulary and checking whether its IRI is free. */
@ExtendWith(MockitoExtension.class)
class OntologyCreateOperationTest {

    private OntologyMetadataRepository ontologyMetadataRepository;
    private ConceptMetadataRepository conceptMetadataRepository;
    private JenaTDB2Repository jenaTDB2Repository;
    private OutboxWriter outboxWriter;
    private com.dia.ismdtoolbackend.client.NkdSparqlClient nkdSparqlClient;

    private OntologyCreateOperation operation;

    @BeforeEach
    void setUp() {
        OntologyServiceFixture fixture = new OntologyServiceFixture();
        ontologyMetadataRepository = fixture.ontologyMetadataRepository();
        conceptMetadataRepository = fixture.conceptMetadataRepository();
        jenaTDB2Repository = fixture.jenaTDB2Repository();
        outboxWriter = fixture.outboxWriter();
        nkdSparqlClient = fixture.nkdSparqlClient();
        operation = fixture.createOperation();
    }

    private OntologyIriCheckResponseDto checkIri(OntologyCreateModel model) {
        return operation.checkIri(new OntologyIriCheckRequestDto(model.getNamespace(), model.getNameModel()));
    }

    @Nested
    class CheckIri {

        @Test
        void freeIri_isAvailable_andNothingIsWritten() {
            OntologyIriCheckResponseDto result = checkIri(createModel());

            assertThat(result.iri()).isEqualTo(GRAPH);
            assertThat(result.valid()).isTrue();
            assertThat(result.available()).isTrue();
            verify(ontologyMetadataRepository).findByGraphName(GRAPH);
            verify(ontologyMetadataRepository).findBySlug(SLUG);
            verifyNoMoreInteractions(ontologyMetadataRepository);
            verifyNoInteractions(jenaTDB2Repository, conceptMetadataRepository, outboxWriter);
        }

        @Test
        void takenIri_isUnavailable_andTheExistingRowIsLeftAlone() {
            when(ontologyMetadataRepository.findByGraphName(GRAPH)).thenReturn(Optional.of(ontologyEntity()));

            OntologyIriCheckResponseDto result = checkIri(createModel());

            assertThat(result.iri()).isEqualTo(GRAPH);
            assertThat(result.valid()).isTrue();
            assertThat(result.available()).isFalse();
            verify(ontologyMetadataRepository).findByGraphName(GRAPH);
            verifyNoMoreInteractions(ontologyMetadataRepository);
            verifyNoInteractions(jenaTDB2Repository, outboxWriter);
        }

        @Test
        void invalidNamespace_isInvalid_withoutQueryingTheDatabase() {
            OntologyIriCheckResponseDto result = operation.checkIri(
                    new OntologyIriCheckRequestDto("invalid iri with spaces", createModel().getNameModel()));

            assertThat(result.valid()).isFalse();
            assertThat(result.available()).isFalse();
            verifyNoInteractions(ontologyMetadataRepository, jenaTDB2Repository);
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        void czechNameIsRequired(String czechName) {
            Map<String, String> names = new HashMap<>();
            names.put("en", "Road traffic");
            if (czechName != null) {
                names.put("cs", czechName);
            }

            assertThatThrownBy(() -> operation.checkIri(new OntologyIriCheckRequestDto(NAMESPACE, name(names))))
                    .isInstanceOf(OntologyValidationException.class);
            verifyNoInteractions(ontologyMetadataRepository, jenaTDB2Repository);
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {NAMESPACE, "https://slovník.gov.cz/datový/"})
        void checkedIri_isTheIriCreateWrites(String namespace) {
            OntologyCreateModel model = createModel();
            model.setNamespace(namespace);
            model.setNameModel(name(Map.of("cs", "Silniční provoz", "en", "Road traffic")));
            OntologyIriCheckResponseDto result = checkIri(model);
            assertThat(result.valid()).isTrue();
            clearInvocations(ontologyMetadataRepository);
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).thenReturn(ontologyEntity());

            operation.createOntology(model, USER_ID);

            verify(ontologyMetadataRepository).findByGraphName(result.iri());
            verify(outboxWriter).enqueueCreateGraph(eq(result.iri()), any(Model.class));
        }

        @Test
        void aNameWithoutLetterOrDigit_isRefused_beforeAnythingIsWritten() {
            OntologyCreateModel model = createModel();
            model.setNameModel(name(Map.of("cs", "???")));

            assertThatThrownBy(() -> operation.createOntology(model, USER_ID))
                    .isInstanceOf(OntologyValidationException.class)
                    .hasMessageContaining("písmeno nebo číslici");
            verify(ontologyMetadataRepository, never()).save(any());
            verify(outboxWriter, never()).enqueueCreateGraph(anyString(), any(Model.class));
        }

        @Test
        void sameSlugInAnotherNamespace_isUnavailable_andCreateConflicts() {
            OntologyMetadataEntity existing = ontologyEntity(2L, "https://other.example/" + SLUG);
            when(ontologyMetadataRepository.findBySlug(SLUG)).thenReturn(Optional.of(existing));

            assertThat(checkIri(createModel()).available()).isFalse();
            assertThatThrownBy(() -> operation.createOntology(createModel(), USER_ID))
                    .isInstanceOf(OntologyAlreadyExistsException.class);
            verify(ontologyMetadataRepository, never()).save(any());
        }
    }

    @Nested
    class Create {

        @Test
        void newIri_savesMetadataAndQueuesTheGraph() {
            when(ontologyMetadataRepository.findByGraphName(anyString())).thenReturn(Optional.empty());
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).thenReturn(ontologyEntity());

            OntologySummaryDto result = operation.createOntology(createModel(), USER_ID);

            assertThat(result.getId()).isEqualTo(ONTOLOGY_ID);
            assertThat(result.getGraphName()).isEqualTo(GRAPH);
            assertThat(result.getConceptCount()).isZero();
            verify(outboxWriter).enqueueCreateGraph(eq(GRAPH), any(Model.class));
            verify(ontologyMetadataRepository).save(argThat(saved -> USER_ID.equals(saved.getUserId())));
        }

        /** The holder may be another user's vocabulary with another name. */
        @Test
        void existingIri_isRefused() {
            when(ontologyMetadataRepository.findByGraphName(anyString())).thenReturn(Optional.of(ontologyEntity()));

            assertThatThrownBy(() -> operation.createOntology(createModel(), USER_ID))
                    .isInstanceOf(OntologyAlreadyExistsException.class)
                    .hasMessageContaining(GRAPH);
            verify(ontologyMetadataRepository, never()).save(any(OntologyMetadataEntity.class));
            verifyNoInteractions(outboxWriter);
        }

        /** The IRI is checked right after the validator: a taken one builds no RDF. */
        @Test
        void aTakenIri_isRefusedBeforeTheGraphIsBuilt() {
            when(ontologyMetadataRepository.findByGraphName(anyString())).thenReturn(Optional.of(ontologyEntity()));

            try (MockedStatic<OntologyModelFactory> factory = mockStatic(OntologyModelFactory.class)) {
                assertThatThrownBy(() -> operation.createOntology(createModel(), USER_ID))
                        .isInstanceOf(OntologyAlreadyExistsException.class);
                assertThatThrownBy(() -> operation.createWithConcepts(
                        com.dia.ismdtoolbackend.support.VocabularyCreationRequests.sample(), USER_ID))
                        .isInstanceOf(OntologyAlreadyExistsException.class);
                factory.verifyNoInteractions();
            }
            verify(conceptMetadataRepository, never()).findByConceptIri(anyString());
        }

        /**
         * The request's own concepts are named by {@code ref}; an IRI in the new vocabulary's namespace names nothing
         * the request creates, so it is refused rather than stored as a dangling reference.
         */
        @Test
        void anIriIntoTheNewVocabulary_isRefusedBeforeTheGraphIsBuilt() {
            var sample = com.dia.ismdtoolbackend.support.VocabularyCreationRequests.sample();
            String ghost = com.dia.ismdtoolbackend.support.VocabularyCreationRequests.GRAPH + "/pojem/duch";
            var r = sample.relationships().get(0);
            var request = new com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto(
                    sample.ontology(), sample.classes(), sample.attributes(),
                    List.of(new com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto.RelationshipDto(
                            r.ref(), r.sourceClass(),
                            new com.dia.ismdtoolbackend.controller.dto.ai.AiConceptReferenceDto(null, ghost),
                            r.name(), r.definition(), r.explanation(), r.legalAct())));

            try (MockedStatic<OntologyModelFactory> factory = mockStatic(OntologyModelFactory.class)) {
                assertThatThrownBy(() -> operation.createWithConcepts(request, USER_ID))
                        .isInstanceOf(com.dia.ismdtoolbackend.exception.ConceptValidationException.class)
                        .hasMessageContaining("pomocí ref: " + ghost);
                factory.verifyNoInteractions();
            }
            verifyNoInteractions(outboxWriter);
        }

        /** A concurrent create took the slug between the check and the insert. */
        @Test
        void anIriTakenMeanwhile_isReportedAsTaken() {
            doThrow(new org.springframework.dao.DuplicateKeyException("slug")).when(ontologyMetadataRepository).flush();

            assertThatThrownBy(() -> operation.createOntology(createModel(), USER_ID))
                    .isInstanceOf(OntologyAlreadyExistsException.class);
            verifyNoInteractions(outboxWriter);
        }

        @Test
        void nullRequest_throws() {
            assertThatThrownBy(() -> operation.createOntology(null, USER_ID))
                    .isInstanceOf(OntologyInputException.class)
                    .hasMessageContaining("prázdná");
        }

        @Test
        void invalidNamespace_throws() {
            OntologyCreateModel model = createModel();
            model.setNamespace("invalid iri with spaces");

            assertThatThrownBy(() -> operation.createOntology(model, USER_ID))
                    .isInstanceOf(OntologyValidationException.class)
                    .hasMessageContaining("Neplatné IRI slovníku");
            verifyNoInteractions(ontologyMetadataRepository, outboxWriter);
        }

        @Test
        void aRefusedVocabularyIsNeitherSavedNorQueued() {
            OfnWriteGate refusingGate = mock(OfnWriteGate.class);
            OfnConformanceException refusal = new OfnConformanceException(OfnConformanceException.Context.WRITE,
                    GRAPH, List.of(new ConformanceIssue(ConformanceIssue.Kind.VOCABULARY_INVALID, GRAPH, "", "typ")));
            doThrow(refusal).when(refusingGate).requireWritableVocabulary(any(Model.class), eq(GRAPH));
            OntologyServiceFixture fixture = new OntologyServiceFixture().ofnWriteGate(refusingGate);

            assertThatThrownBy(() -> fixture.createOperation().createOntology(createModel(), USER_ID)).isSameAs(refusal);
            verify(fixture.ontologyMetadataRepository(), never()).save(any());
            verifyNoInteractions(fixture.outboxWriter());
        }

        @Test
        void aRefusedVocabularyWithConceptsIsNeitherSavedNorQueued() {
            OfnWriteGate refusingGate = mock(OfnWriteGate.class);
            String graph = com.dia.ismdtoolbackend.support.VocabularyCreationRequests.GRAPH;
            OfnConformanceException refusal = new OfnConformanceException(OfnConformanceException.Context.WRITE,
                    graph, List.of(new ConformanceIssue(ConformanceIssue.Kind.CONCEPT_EXCLUDED, graph + "/pojem/x",
                    "pojmy[0]", "no OWL kind")));
            doThrow(refusal).when(refusingGate).requireWritableVocabulary(any(Model.class), eq(graph));
            OntologyServiceFixture fixture = new OntologyServiceFixture().ofnWriteGate(refusingGate);

            assertThatThrownBy(() -> fixture.createOperation().createWithConcepts(
                    com.dia.ismdtoolbackend.support.VocabularyCreationRequests.sample(), USER_ID)).isSameAs(refusal);
            verify(fixture.ontologyMetadataRepository(), never()).save(any());
            verify(fixture.conceptMetadataRepository(), never()).saveAll(any());
            verifyNoInteractions(fixture.outboxWriter());
        }

        @Test
        void failedMetadataSave_queuesNoGraph() {
            when(ontologyMetadataRepository.findByGraphName(anyString())).thenReturn(Optional.empty());
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class)))
                    .thenThrow(new RuntimeException("DB error"));

            assertThatThrownBy(() -> operation.createOntology(createModel(), USER_ID))
                    .isInstanceOf(OntologyProcessingException.class)
                    .hasMessageContaining("Nepodařilo se uložit metadata");
            verifyNoInteractions(jenaTDB2Repository, outboxWriter);
        }
    }

    @Nested
    class Validation {

        static Stream<Arguments> invalidNames() {
            return Stream.of(
                    Arguments.of(new NameModel(), "Název slovníku je povinný"),
                    Arguments.of(name("en", SLUG), "českou variantu"),
                    Arguments.of(name("cs", "   "), "českou variantu"));
        }

        @ParameterizedTest
        @MethodSource("invalidNames")
        void nameWithoutCzechVariant_isRejectedBeforeAnyWrite(NameModel nameModel, String message) {
            OntologyCreateModel model = createModel();
            model.setNameModel(nameModel);

            assertThatThrownBy(() -> operation.createOntology(model, USER_ID))
                    .isInstanceOf(OntologyValidationException.class)
                    .hasMessageContaining(message);
            verifyNoInteractions(ontologyMetadataRepository, outboxWriter);
        }

        @Test
        void descriptionWithoutCzechVariant_isRejected() {
            OntologyCreateModel model = createModel();
            model.setDescriptionModel(description("en", "English only description"));

            assertThatThrownBy(() -> operation.createOntology(model, USER_ID))
                    .isInstanceOf(OntologyValidationException.class)
                    .hasMessageContaining("Popis slovníku");
            verifyNoInteractions(ontologyMetadataRepository, outboxWriter);
        }

        @Test
        void emptyDescription_isAccepted() {
            OntologyCreateModel model = createModel();
            model.setDescriptionModel(new DescriptionModel());
            when(ontologyMetadataRepository.findByGraphName(anyString())).thenReturn(Optional.empty());
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class))).thenReturn(ontologyEntity());

            assertThat(operation.createOntology(model, USER_ID)).isNotNull();
        }
    }

    /** AI create: a domain on a published NKD concept fails the whole request (per-concept reject if it proves common). */
    @Nested
    class NkdDomainRange {

        private static final String NKD_CLASS = "https://slovník.gov.cz/generický/veřejný-sektor/pojem/adresa";
        private static final String NKD_TARGET = "https://slovník.gov.cz/generický/veřejný-sektor/pojem/osoba";

        /** {@code sample()} with the attribute's class and the relationship's target pointing at NKD. */
        private com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto request() {
            var sample = com.dia.ismdtoolbackend.support.VocabularyCreationRequests.sample();
            var nkd = (java.util.function.Function<String, com.dia.ismdtoolbackend.controller.dto.ai.AiConceptReferenceDto>)
                    iri -> new com.dia.ismdtoolbackend.controller.dto.ai.AiConceptReferenceDto(null, iri);
            var a = sample.attributes().get(0);
            var r = sample.relationships().get(0);
            return new com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto(sample.ontology(),
                    sample.classes(),
                    List.of(new com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto.AttributeDto(
                            a.ref(), nkd.apply(NKD_CLASS), a.name(), a.definition(), a.explanation(), a.legalAct(),
                            a.dataType())),
                    List.of(new com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto.RelationshipDto(
                            r.ref(), r.sourceClass(), nkd.apply(NKD_TARGET), r.name(), r.definition(), r.explanation(),
                            r.legalAct())));
        }

        @Test
        void aDomainOnAPublishedNkdConceptFailsTheWholeRequest_andWritesNothing() {
            when(nkdSparqlClient.findPublishedAmong(anyList())).thenReturn(Optional.of(java.util.Set.of(NKD_CLASS)));

            assertThatThrownBy(() -> operation.createWithConcepts(request(), USER_ID))
                    .isInstanceOf(OntologyValidationException.class)
                    .hasMessageContaining(NKD_CLASS)
                    .hasMessageContaining("/hmotnost");
            verify(ontologyMetadataRepository, never()).save(any());
            verify(conceptMetadataRepository, never()).saveAll(any());
            verifyNoInteractions(outboxWriter);
        }

        /** Before the transaction: one publication check over the attribute domain; a relationship target is a range. */
        @Test
        void prefetchAsksAboutExternalLinkTargets() {
            when(nkdSparqlClient.findPublishedAmong(anyList())).thenReturn(Optional.of(java.util.Set.of()));

            operation.prefetchNkd(request());

            verify(nkdSparqlClient).findPublishedAmong(List.of(NKD_CLASS, NKD_TARGET));
            org.mockito.Mockito.verifyNoMoreInteractions(nkdSparqlClient);
        }

        @Test
        void aPrefetchedAnswerIsUsedWithoutAskingNkdAgain() {
            when(nkdSparqlClient.findPublishedAmong(anyList())).thenReturn(Optional.of(java.util.Set.of(NKD_CLASS)));
            var nkd = operation.prefetchNkd(request());
            org.mockito.Mockito.clearInvocations(nkdSparqlClient);

            assertThatThrownBy(() -> operation.createWithConcepts(request(), USER_ID, nkd))
                    .isInstanceOf(OntologyValidationException.class);
            verifyNoInteractions(nkdSparqlClient);
        }

        /** Not published, or NKD not answering: the create goes on to save. */
        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
        void otherwiseTheCreateProceedsToSave(boolean nkdAnswers) {
            when(nkdSparqlClient.findPublishedAmong(anyList()))
                    .thenReturn(nkdAnswers ? Optional.of(java.util.Set.of(NKD_TARGET)) : Optional.empty());
            when(ontologyMetadataRepository.save(any(OntologyMetadataEntity.class)))
                    .thenThrow(new IllegalStateException("reached save"));

            assertThatThrownBy(() -> operation.createWithConcepts(request(), USER_ID)).hasMessageContaining("reached save");
        }
    }
}
