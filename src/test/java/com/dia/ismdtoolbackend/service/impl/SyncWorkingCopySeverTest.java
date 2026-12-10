package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.controller.dto.GetConceptDto;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.OntologyDetailModel;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.utility.published.WorkingCopySyncFields;
import org.apache.jena.rdf.model.ModelFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The sever decision in {@code syncWorkingCopy}: accepting every deviating syncable field keeps the
 * concept a working copy; accepting only some of them severs it to a draft.
 *
 * <p>The sever is irreversible through the API — {@code is_published} only ever flips to false here —
 * so both directions are pinned. A real {@link WorkingCopySyncFields} is used rather than a mock so
 * the arithmetic runs against the true field vocabulary.
 */
@ExtendWith(MockitoExtension.class)
class SyncWorkingCopySeverTest {

    private static final Long CONCEPT_ID = 7L;
    private static final String SLUG = "test-slovnik-obec";
    private static final String GRAPH = "https://slovník.gov.cz/test-slovnik";
    private static final String IRI = GRAPH + "/pojem/obec";

    @Mock
    private ConceptMetadataRepository conceptMetadataRepository;
    @Mock
    private NkdSparqlClient nkdSparqlClient;
    @Mock
    private JenaTDB2Repository jenaTDB2Repository;

    @Mock
    private ConceptEditOperation editOperation;
    @Mock
    private ConceptDetailReader detailReader;

    private WorkingCopySyncOperation service;
    private ConceptMetadataEntity metadata;

    @BeforeEach
    void setUp() {
        metadata = new ConceptMetadataEntity();
        metadata.setId(CONCEPT_ID);
        metadata.setSlug(SLUG);
        metadata.setConceptIri(IRI);
        metadata.setConceptType(ConceptType.TRIDA);
        metadata.setGraphName(GRAPH);
        metadata.setIsPublished(true);

        service = new WorkingCopySyncOperation(conceptMetadataRepository, jenaTDB2Repository, nkdSparqlClient,
                new ConceptDeviationComparator(), new WorkingCopySyncFields(),
                new ConceptAccessGuard(conceptMetadataRepository), editOperation, detailReader);

        // Working baseline, lenient because the tests that sync nothing stop before these reads.
        // The data-classification carry-through reads the concept's current RDF; an empty graph means
        // "nothing recorded", which is a valid state and keeps these tests focused on the sever.
        lenient().when(jenaTDB2Repository.fetchGraph(anyString()))
                .thenReturn(ModelFactory.createDefaultModel());
        // The plan reads unlocked; the write takes the locking read. Lenient: a sync refused while planning
        // never reaches the lock.
        lenient().when(conceptMetadataRepository.findWithLockById(CONCEPT_ID)).thenReturn(Optional.of(metadata));
        lenient().when(conceptMetadataRepository.findById(CONCEPT_ID)).thenReturn(Optional.of(metadata));
    }

    /** Plan (NKD and reads, no lock), then write, as {@code ConceptServiceImpl} runs them. */
    private String sync(Long conceptId, List<String> fields) {
        return service.applySync(conceptId, service.planSync(conceptId, fields));
    }

    /**
     * Sets up a local concept that differs from its NKD twin on exactly {@code fields}.
     *
     * <p>Both sides are real {@code ConceptDetailModel}s run through the real
     * {@link ConceptDeviationComparator} — the deviation is never hand-built. A synthetic deviation
     * would not reproduce what the comparator actually emits, which is how the empty-vs-null defect
     * stayed invisible to the suite.
     */
    private void deviatingOn(String... fields) {
        Set<String> differing = Set.of(fields);
        OntologyDetailModel.ConceptDetailModel local = detail(
                differing.contains("popis") ? "Místní popis" : "Popis",
                differing.contains("definice") ? "Místní definice" : "Definice");
        OntologyDetailModel.ConceptDetailModel published = detail("Popis", "Definice");

        GetConceptDto dto = new GetConceptDto();
        dto.setConceptDetail(local);
        when(detailReader.getConceptDetail(SLUG)).thenReturn(dto);
        when(nkdSparqlClient.fetchPublishedConcept(anyString())).thenReturn(Optional.of(published));
    }

    private static OntologyDetailModel.ConceptDetailModel detail(String description, String definition) {
        return OntologyDetailModel.ConceptDetailModel.builder()
                .name(Map.of("cs", "Obec"))
                .description(Map.of("cs", description))
                .definition(Map.of("cs", definition))
                .build();
    }

    /** A local concept identical to its twin — nothing to sync. */
    private void noDeviation() {
        GetConceptDto dto = new GetConceptDto();
        dto.setConceptDetail(detail("Popis", "Definice"));
        when(detailReader.getConceptDetail(SLUG)).thenReturn(dto);
        when(nkdSparqlClient.fetchPublishedConcept(anyString()))
                .thenReturn(Optional.of(detail("Popis", "Definice")));
    }

    /**
     * The edit only enqueues its RDF delta, so a detail read inside the sync would return the pre-sync
     * graph. The detail is read once, before the edit, and the slug is handed back for the caller to read.
     */
    @Test
    void readsTheDetailOnlyBeforeTheEdit_andReturnsTheSlug() {
        deviatingOn("definice");

        String slug = sync(CONCEPT_ID, List.of("definice"));

        assertThat(slug).isEqualTo(SLUG);
        InOrder inOrder = inOrder(detailReader, editOperation);
        inOrder.verify(detailReader).getConceptDetail(SLUG);
        inOrder.verify(editOperation).editConcept(eq(CONCEPT_ID), any(), eq(false), any());
        inOrder.verifyNoMoreInteractions();
    }

    /** Everything that reads NKD runs while planning, before the row lock is taken. */
    @Test
    void planningReadsNkdWithoutTheRowLock() {
        deviatingOn("definice");

        WorkingCopySyncOperation.SyncPlan plan = service.planSync(CONCEPT_ID, List.of("definice"));

        verify(nkdSparqlClient).fetchPublishedConcept(IRI);
        verify(editOperation).prefetchNkd(eq(CONCEPT_ID), any());
        verify(conceptMetadataRepository, never()).findWithLockById(any());
        assertThat(plan.sever()).isFalse();
    }

    /** The plan describes the state it read; a concept changed since is refused, not overwritten. */
    @Test
    void aConceptChangedSinceThePlan_isRefusedUnderTheLock() {
        deviatingOn("definice");
        metadata.setUpdatedAt(java.time.LocalDateTime.of(2026, 11, 18, 10, 0));
        WorkingCopySyncOperation.SyncPlan plan = service.planSync(CONCEPT_ID, List.of("definice"));
        metadata.setUpdatedAt(java.time.LocalDateTime.of(2026, 11, 18, 10, 1));

        assertThatThrownBy(() -> service.applySync(CONCEPT_ID, plan))
                .as("409 EDIT_CONFLICT, not a validation error")
                .isInstanceOf(com.dia.ismdtoolbackend.exception.EditConflictException.class)
                .hasMessageContaining("mezitím upraven");
        verify(editOperation, never()).editConcept(anyLong(), any(), anyBoolean(), any());
    }

    @Test
    void aConceptSeveredSinceThePlan_isRefusedUnderTheLock() {
        deviatingOn("definice");
        WorkingCopySyncOperation.SyncPlan plan = service.planSync(CONCEPT_ID, List.of("definice"));
        metadata.setIsPublished(false);

        assertThatThrownBy(() -> service.applySync(CONCEPT_ID, plan))
                .isInstanceOf(OntologyValidationException.class);
        verify(editOperation, never()).editConcept(anyLong(), any(), anyBoolean(), any());
    }

    /** The write reads NKD only through the plan's prefetched answers. */
    @Test
    void theEditGetsThePlansNkdAnswers() {
        deviatingOn("definice");
        com.dia.ismdtoolbackend.service.snapshot.NkdLookup nkd =
                org.mockito.Mockito.mock(com.dia.ismdtoolbackend.service.snapshot.NkdLookup.class);
        when(editOperation.prefetchNkd(eq(CONCEPT_ID), any())).thenReturn(nkd);

        sync(CONCEPT_ID, List.of("definice"));

        verify(editOperation).editConcept(eq(CONCEPT_ID), any(), eq(false), eq(nkd));
    }

    /** Edits merge names by language: a language the twin lacks is sent blank, so the copy ends up equal to it. */
    @Test
    void acceptingTheNameClearsTheLanguagesTheTwinLacks() {
        var graph = ModelFactory.createDefaultModel();
        graph.createResource(IRI).addProperty(org.apache.jena.vocabulary.SKOS.prefLabel, "Město", "cs")
                .addProperty(org.apache.jena.vocabulary.SKOS.prefLabel, "Town", "en");
        when(jenaTDB2Repository.fetchGraph(anyString())).thenReturn(graph);
        GetConceptDto dto = new GetConceptDto();
        dto.setConceptDetail(OntologyDetailModel.ConceptDetailModel.builder()
                .name(Map.of("cs", "Město", "en", "Town")).build());
        when(detailReader.getConceptDetail(SLUG)).thenReturn(dto);
        when(nkdSparqlClient.fetchPublishedConcept(anyString())).thenReturn(Optional.of(
                OntologyDetailModel.ConceptDetailModel.builder().name(Map.of("cs", "Obec")).build()));

        WorkingCopySyncOperation.SyncPlan plan = service.planSync(CONCEPT_ID, List.of("název"));

        assertThat(plan.editModel().getNameModel().getName()).isEqualTo(Map.of("cs", "Obec", "en", ""));
        assertThat(plan.sever()).isFalse();
    }

    /** A twin without a Czech name must not cost the copy its own. */
    @Test
    void acceptingANameWithoutCzechClearsNothing() {
        var graph = ModelFactory.createDefaultModel();
        graph.createResource(IRI).addProperty(org.apache.jena.vocabulary.SKOS.prefLabel, "Město", "cs");
        when(jenaTDB2Repository.fetchGraph(anyString())).thenReturn(graph);
        GetConceptDto dto = new GetConceptDto();
        dto.setConceptDetail(OntologyDetailModel.ConceptDetailModel.builder().name(Map.of("cs", "Město")).build());
        when(detailReader.getConceptDetail(SLUG)).thenReturn(dto);
        when(nkdSparqlClient.fetchPublishedConcept(anyString())).thenReturn(Optional.of(
                OntologyDetailModel.ConceptDetailModel.builder().name(Map.of("en", "Town")).build()));

        assertThat(service.planSync(CONCEPT_ID, List.of("název")).editModel().getNameModel().getName())
                .isEqualTo(Map.of("en", "Town"));
    }

    /** Local and twin differ on the superclass; the twin's names {@code nkdParent}. */
    private void broaderDeviating(String nkdParent) {
        GetConceptDto dto = new GetConceptDto();
        dto.setConceptDetail(OntologyDetailModel.ConceptDetailModel.builder()
                .name(Map.of("cs", "Obec")).broaderClasses(List.of(GRAPH + "/pojem/nový-rodič")).build());
        when(detailReader.getConceptDetail(SLUG)).thenReturn(dto);
        when(nkdSparqlClient.fetchPublishedConcept(anyString())).thenReturn(Optional.of(
                OntologyDetailModel.ConceptDetailModel.builder()
                        .name(Map.of("cs", "Obec")).broaderClasses(List.of(nkdParent)).build()));
    }

    @Test
    void acceptingAValueNamingAConceptGoneFromTheVocabulary_isRefused_andNothingIsWritten() {
        String renamedAway = GRAPH + "/pojem/rodič";
        broaderDeviating(renamedAway);
        when(conceptMetadataRepository.findByConceptIriIn(List.of(renamedAway))).thenReturn(List.of());

        assertThatThrownBy(() -> sync(CONCEPT_ID, List.of("nadřazená-třída")))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining(renamedAway);
        verify(editOperation, never()).editConcept(any(), any(), anyBoolean(), any());
    }

    @Test
    void acceptingAValueNamingALiveConceptOfTheVocabulary_isWritten() {
        String live = GRAPH + "/pojem/rodič";
        ConceptMetadataEntity parent = new ConceptMetadataEntity();
        parent.setConceptIri(live);
        parent.setGraphName(GRAPH);
        broaderDeviating(live);
        when(conceptMetadataRepository.findByConceptIriIn(List.of(live))).thenReturn(List.of(parent));

        sync(CONCEPT_ID, List.of("nadřazená-třída"));

        verify(editOperation).editConcept(eq(CONCEPT_ID), any(), anyBoolean(), any());
    }

    @Test
    void aForeignTarget_isNotLookedUp() {
        broaderDeviating("https://slovník.gov.cz/jiný-slovník/pojem/rodič");

        sync(CONCEPT_ID, List.of("nadřazená-třída"));

        verify(conceptMetadataRepository, never()).findByConceptIriIn(any());
        verify(editOperation).editConcept(eq(CONCEPT_ID), any(), anyBoolean(), any());
    }

    @Test
    void acceptingEveryDeviatingField_keepsItAWorkingCopy() {
        deviatingOn("popis", "definice");

        sync(CONCEPT_ID, List.of("popis", "definice"));

        verify(conceptMetadataRepository, never()).save(any());
        assertThat(metadata.getIsPublished()).as("accepting everything must not sever").isTrue();
    }

    @Test
    void acceptingOnlySomeDeviatingFields_severs() {
        deviatingOn("popis", "definice");

        sync(CONCEPT_ID, List.of("popis"));

        ArgumentCaptor<ConceptMetadataEntity> saved = ArgumentCaptor.forClass(ConceptMetadataEntity.class);
        verify(conceptMetadataRepository).save(saved.capture());
        assertThat(saved.getValue().getIsPublished())
                .as("accepting a strict subset must sever the working copy")
                .isFalse();
    }

    /** The boundary: one deviating field, accepted. Sizes are equal, so this must NOT sever. */
    @Test
    void singleDeviatingField_accepted_doesNotSever() {
        deviatingOn("definice");

        sync(CONCEPT_ID, List.of("definice"));

        verify(conceptMetadataRepository, never()).save(any());
    }

    /** Duplicates must not inflate the accepted count into a false "accepted everything". */
    @Test
    void duplicateAcceptedKeys_stillSever_whenTheyCoverOnlyPartOfTheDeviation() {
        deviatingOn("popis", "definice");

        sync(CONCEPT_ID, List.of("popis", "popis"));

        ArgumentCaptor<ConceptMetadataEntity> saved = ArgumentCaptor.forClass(ConceptMetadataEntity.class);
        verify(conceptMetadataRepository).save(saved.capture());
        assertThat(saved.getValue().getIsPublished())
                .as("two copies of one key cover one of two deviating fields — still a strict subset")
                .isFalse();
    }

    @Test
    void notAWorkingCopy_isRejected() {
        metadata.setIsPublished(false);

        OntologyValidationException e = assertThatExceptionOfType(OntologyValidationException.class)
                .isThrownBy(() -> sync(CONCEPT_ID, List.of("definice")))
                .actual();

        assertThat(e).hasMessageContaining("není pracovní kopií");
        verify(conceptMetadataRepository, never()).save(any());
    }

    @Test
    void noDeviation_isRejected() {
        noDeviation();

        OntologyValidationException e = assertThatExceptionOfType(OntologyValidationException.class)
                .isThrownBy(() -> sync(CONCEPT_ID, List.of("definice")))
                .actual();

        assertThat(e).hasMessageContaining("neliší");
    }

    @Test
    void nonSyncableKey_isRejected_andNothingIsSevered() {
        deviatingOn("definice");

        assertThatThrownBy(() -> sync(CONCEPT_ID, List.of(WorkingCopySyncFields.TYPE_KEY)))
                .isInstanceOf(OntologyValidationException.class);

        verify(conceptMetadataRepository, never()).save(any());
    }

    @Test
    void unknownKey_isRejected_andNothingIsSevered() {
        deviatingOn("definice");

        assertThatThrownBy(() -> sync(CONCEPT_ID, List.of("neexistující-pole")))
                .isInstanceOf(OntologyValidationException.class);

        verify(conceptMetadataRepository, never()).save(any());
    }

    @Test
    void nkdConceptGoneAtApplyTime_isRejected_andNothingIsSevered() {
        // Rejected on the NKD read, before the local detail is consulted.
        when(nkdSparqlClient.fetchPublishedConcept(anyString())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> sync(CONCEPT_ID, List.of("definice")))
                .isInstanceOf(OntologyValidationException.class);

        verify(conceptMetadataRepository, never()).save(any());
    }

    // ---- public/private + provision coupling ------------------------------------------------------

    /** Local public, NKD private (with the given provisions), so "veřejnost-údaje" deviates. */
    private void publicLocal_privateNkd(List<String> nkdProvisions) {
        OntologyDetailModel.ConceptDetailModel local = OntologyDetailModel.ConceptDetailModel.builder()
                .name(Map.of("cs", "Obec")).types(List.of("Třída", "Veřejný údaj")).build();
        OntologyDetailModel.ConceptDetailModel published = OntologyDetailModel.ConceptDetailModel.builder()
                .name(Map.of("cs", "Obec")).types(List.of("Třída", "Neveřejný údaj"))
                .privacyProvisions(nkdProvisions).build();

        GetConceptDto dto = new GetConceptDto();
        dto.setConceptDetail(local);
        when(detailReader.getConceptDetail(SLUG)).thenReturn(dto);
        when(nkdSparqlClient.fetchPublishedConcept(anyString())).thenReturn(Optional.of(published));
    }

    @Test
    void syncToPrivate_withoutValidProvisionInNkd_isRejected400() {
        publicLocal_privateNkd(List.of());   // private twin but NO provision — invalid shape

        OntologyValidationException e = assertThatExceptionOfType(OntologyValidationException.class)
                .isThrownBy(() -> sync(CONCEPT_ID, List.of(WorkingCopySyncFields.IS_PUBLIC_KEY)))
                .actual();

        assertThat(e).hasMessageContaining("neveřejnost");
        verify(editOperation, never()).editConcept(anyLong(), any(), anyBoolean(), any());
    }

    private static final List<String> FLAG_AND_PROVISION =
            List.of(WorkingCopySyncFields.IS_PUBLIC_KEY, WorkingCopySyncFields.PRIVACY_PROVISIONS_KEY);

    @Test
    void syncToPrivate_flagWithoutTheProvision_isRejected400() {
        publicLocal_privateNkd(List.of("https://provision/§1"));

        assertThatThrownBy(() -> sync(CONCEPT_ID, List.of(WorkingCopySyncFields.IS_PUBLIC_KEY)))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining("vyberte k převzetí i ustanovení");
        verify(editOperation, never()).editConcept(anyLong(), any(), anyBoolean(), any());
    }

    @Test
    void syncToPrivate_withTheProvision_writesBoth() {
        publicLocal_privateNkd(List.of("https://provision/§1"));

        sync(CONCEPT_ID, FLAG_AND_PROVISION);

        ArgumentCaptor<com.dia.ismdtoolbackend.models.concept.ConceptEditModel> edit =
                ArgumentCaptor.forClass(com.dia.ismdtoolbackend.models.concept.ConceptEditModel.class);
        verify(editOperation).editConcept(anyLong(), edit.capture(), eq(false), any());
        var klass = (com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel) edit.getValue();
        assertThat(klass.getIsPublic()).isFalse();
        assertThat(klass.getPrivacyProvisions()).isEqualTo(List.of("https://provision/§1"));
        assertThat(metadata.getIsPublished()).as("everything deviating accepted → no sever").isTrue();
    }

    @Test
    void syncToPublic_clearsTheProvision_andCountsItAsAccepted() {
        OntologyDetailModel.ConceptDetailModel local = OntologyDetailModel.ConceptDetailModel.builder()
                .name(Map.of("cs", "Obec")).types(List.of("Třída", "Neveřejný údaj"))
                .privacyProvisions(List.of("https://provision/§1")).build();
        OntologyDetailModel.ConceptDetailModel published = OntologyDetailModel.ConceptDetailModel.builder()
                .name(Map.of("cs", "Obec")).types(List.of("Třída", "Veřejný údaj")).privacyProvisions(List.of()).build();
        GetConceptDto dto = new GetConceptDto();
        dto.setConceptDetail(local);
        when(detailReader.getConceptDetail(SLUG)).thenReturn(dto);
        when(nkdSparqlClient.fetchPublishedConcept(anyString())).thenReturn(Optional.of(published));

        sync(CONCEPT_ID, List.of(WorkingCopySyncFields.IS_PUBLIC_KEY));

        ArgumentCaptor<com.dia.ismdtoolbackend.models.concept.ConceptEditModel> edit =
                ArgumentCaptor.forClass(com.dia.ismdtoolbackend.models.concept.ConceptEditModel.class);
        verify(editOperation).editConcept(anyLong(), edit.capture(), eq(false), any());
        var klass = (com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel) edit.getValue();
        assertThat(klass.getIsPublic()).isTrue();
        assertThat(klass.getPrivacyProvisions()).isEmpty();
        assertThat(metadata.getIsPublished()).as("the cleared provision is part of going public → no sever").isTrue();
    }

    @Test
    void aValueTheEditRefuses_isReportedAsComingFromNkd() {
        deviatingOn("definice");
        when(editOperation.editConcept(anyLong(), any(), anyBoolean(), any())).thenThrow(
                new com.dia.ismdtoolbackend.exception.ConceptValidationException("Neplatné hodnoty v úpravě pojmu",
                        "definingLegalSource='x' (není kanonické e-Sbírka ELI IRI)"));

        assertThatThrownBy(() -> sync(CONCEPT_ID, List.of("definice")))
                .isInstanceOf(com.dia.ismdtoolbackend.exception.ConceptValidationException.class)
                .hasMessage("Hodnoty převzaté z NKD nelze uložit: definingLegalSource='x' (není kanonické e-Sbírka ELI IRI)");
    }

    @Test
    void aOneSentenceRefusal_keepsItsWholeMessage() {
        deviatingOn("definice");
        when(editOperation.editConcept(anyLong(), any(), anyBoolean(), any())).thenThrow(
                new com.dia.ismdtoolbackend.exception.ConceptValidationException("Název je příliš dlouhý."));

        assertThatThrownBy(() -> sync(CONCEPT_ID, List.of("definice")))
                .hasMessage("Hodnoty převzaté z NKD nelze uložit: Název je příliš dlouhý.");
    }
}