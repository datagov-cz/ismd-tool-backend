package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.audit.DeleteAuditWriter;
import com.dia.ismdtoolbackend.controller.dto.LinkSnapshotDto;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.NkdConceptSnapshotEntity;
import com.dia.ismdtoolbackend.enums.SnapshotLinkType;
import com.dia.ismdtoolbackend.enums.SnapshotOrigin;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.concept.PublishedConceptDeviationModel;
import com.dia.ismdtoolbackend.models.concept.PublishedConceptDeviationModel.DeviationStatus;
import com.dia.ismdtoolbackend.outbox.OutboxRelayTrigger;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.NkdConceptSnapshotRepository;
import com.dia.ismdtoolbackend.service.NkdSnapshotService;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.RDFS;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NkdSnapshotEndpointServiceImplTest {

    private static final Long CONCEPT_ID = 1L;
    private static final Long SNAPSHOT_ID = 7L;
    private static final String GRAPH = "https://example.org/slovnik/mestys";
    private static final String OWNER_IRI = GRAPH + "/pojem/budova";
    private static final String NKD_IRI = "https://slovník.gov.cz/agendový/104/pojem/adresní-místo";

    @Mock private NkdConceptSnapshotRepository snapshotRepository;
    @Mock private NkdSnapshotService nkdSnapshotService;
    @Mock private JenaTDB2Repository jenaTDB2Repository;
    @Mock private ConceptMetadataRepository conceptMetadataRepository;
    @Mock private OutboxWriter outboxWriter;
    @Mock private OutboxRelayTrigger outboxRelayTrigger;
    @Mock private com.dia.ismdtoolbackend.client.NkdSparqlClient nkdSparqlClient;
    @Mock private DeviationResolutionEnricher deviationEnricher;
    @Mock private DeleteAuditWriter deleteAuditWriter;
    @Mock private org.springframework.transaction.PlatformTransactionManager txManager;

    private NkdSnapshotEndpointServiceImpl service;

    private ConceptMetadataEntity owner;
    private NkdConceptSnapshotEntity snapshot;

    @BeforeEach
    void setUp() {
        service = new NkdSnapshotEndpointServiceImpl(snapshotRepository, nkdSnapshotService, jenaTDB2Repository,
                conceptMetadataRepository, outboxWriter, outboxRelayTrigger, nkdSparqlClient, deviationEnricher,
                new ConceptWriteTransaction(txManager), deleteAuditWriter);
        owner = new ConceptMetadataEntity();
        owner.setId(CONCEPT_ID);
        owner.setConceptIri(OWNER_IRI);
        owner.setGraphName(GRAPH);

        snapshot = new NkdConceptSnapshotEntity();
        snapshot.setNkdIri(NKD_IRI);
        // A row left behind by an earlier vocabulary rename: the owner says where the concept is.
        snapshot.setGraphName("https://example.org/slovnik/stary-nazev");
        snapshot.setOrigin(SnapshotOrigin.LINK_TARGET);
        snapshot.setLinkPredicate(SnapshotLinkType.BROADER_CLASS.value());
        snapshot.setOwningConcept(owner);

    }

    private record FlushedDelta(Set<Statement> removed, Set<Statement> added) { }

    /** The one owner-keyed upsert's remove and add sets. */
    private FlushedDelta capturedFlush() {
        ArgumentCaptor<Set<Statement>> removed = ArgumentCaptor.captor();
        ArgumentCaptor<Set<Statement>> added = ArgumentCaptor.captor();
        verify(outboxWriter).enqueueUpsert(eq(GRAPH), eq(OWNER_IRI), removed.capture(), added.capture());
        return new FlushedDelta(removed.getValue(), added.getValue());
    }

    /** Update refreshes the PostgreSQL copy only: no RDF is queued and the owner row is not touched. */
    @Test
    void update_refreshesAndReturnsDto_writesNoRdf() {
        LocalDateTime before = LocalDateTime.now().minusDays(1);
        owner.setUpdatedAt(before);
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        when(nkdSnapshotService.createOrRefreshSnapshot(eq(owner), eq(NKD_IRI),
                eq(SnapshotLinkType.BROADER_CLASS.value()), any())).thenReturn(snapshot);
        when(nkdSnapshotService.evaluateDeviation(eq(snapshot), any()))
                .thenReturn(PublishedConceptDeviationModel.builder().status(DeviationStatus.HAS_DEVIATIONS).build());

        LinkSnapshotDto dto = service.updateSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        assertThat(dto.getStatus()).isEqualTo(DeviationStatus.HAS_DEVIATIONS);
        verifyNoInteractions(outboxWriter, jenaTDB2Repository);
        verify(conceptMetadataRepository, never()).save(any());
        assertThat(owner.getUpdatedAt()).isEqualTo(before);
    }

    /** NKD is read before the transaction opens; the deviation's labels are resolved after it commits. */
    @Test
    void update_readsNkdBeforeTheTransaction_andEnrichesAfterCommit() {
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        when(nkdSparqlClient.fetchPublishedConceptWithScheme(NKD_IRI)).thenAnswer(inv -> {
            verifyNoInteractions(txManager);
            return Optional.empty();
        });
        when(nkdSnapshotService.createOrRefreshSnapshot(eq(owner), eq(NKD_IRI), anyString(), any()))
                .thenReturn(snapshot);
        PublishedConceptDeviationModel deviation =
                PublishedConceptDeviationModel.builder().status(DeviationStatus.HAS_DEVIATIONS).build();
        when(nkdSnapshotService.evaluateDeviation(eq(snapshot), any())).thenReturn(deviation);

        LinkSnapshotDto dto = service.updateSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        assertThat(dto.getDeviation()).isSameAs(deviation);
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(nkdSparqlClient, txManager, deviationEnricher);
        order.verify(nkdSparqlClient).fetchPublishedConceptWithScheme(NKD_IRI);
        order.verify(txManager).getTransaction(any());
        order.verify(txManager).commit(any());
        order.verify(deviationEnricher).enrich(deviation);
    }

    /** A concept NKD no longer has is reported; the owner's link and the copy stay for the user to remove. */
    @Test
    void update_nkdGone_reportsOnly_keepsTheLink() {
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        when(nkdSnapshotService.createOrRefreshSnapshot(eq(owner), eq(NKD_IRI), anyString(), any()))
                .thenReturn(snapshot);
        when(nkdSnapshotService.evaluateDeviation(eq(snapshot), any())).thenReturn(PublishedConceptDeviationModel
                .builder().status(DeviationStatus.CONCEPT_NOT_FOUND_IN_NKD).build());

        LinkSnapshotDto dto = service.updateSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        assertThat(dto.getStatus()).isEqualTo(DeviationStatus.CONCEPT_NOT_FOUND_IN_NKD);
        assertThat(dto.getAvailableActions()).containsExactly(com.dia.ismdtoolbackend.enums.SnapshotAction.REMOVE);
        verifyNoInteractions(outboxWriter, jenaTDB2Repository);
        verify(nkdSnapshotService, never()).removeSnapshotAndLink(any(), any());
    }

    /**
     * Remove queues exactly the link the service returns, keyed on the owner, and moves the owner's
     * {@code updatedAt}: the stale-base fingerprint a staged diagram overlay is validated against.
     */
    @Test
    void remove_queuesTheTrackedLinkOnTheOwner_andStampsIt() {
        LocalDateTime before = LocalDateTime.now().minusDays(1);
        owner.setUpdatedAt(before);
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        Model g = ModelFactory.createDefaultModel();
        Statement link = g.createStatement(g.getResource(OWNER_IRI), RDFS.subClassOf, g.getResource(NKD_IRI));
        g.add(link);
        when(jenaTDB2Repository.fetchGraph(GRAPH)).thenReturn(g);
        when(nkdSnapshotService.removeSnapshotAndLink(eq(snapshot), eq(Set.of(link)))).thenReturn(Set.of(link));

        service.removeSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        FlushedDelta delta = capturedFlush();
        assertThat(delta.removed()).containsExactly(link);
        assertThat(delta.added()).isEmpty();
        verify(outboxRelayTrigger).nudgeAfterCommit();
        verify(conceptMetadataRepository).save(owner);
        assertThat(owner.getUpdatedAt()).isAfter(before);
        verify(deleteAuditWriter).localCopy(SNAPSHOT_ID, NKD_IRI, GRAPH, OWNER_IRI);
    }

    /** No link left in the graph: the row goes, nothing is queued and the owner is not touched. */
    @Test
    void remove_noLinkLeft_queuesNothing() {
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        when(jenaTDB2Repository.fetchGraph(GRAPH)).thenReturn(ModelFactory.createDefaultModel());
        when(nkdSnapshotService.removeSnapshotAndLink(eq(snapshot), any())).thenReturn(Set.of());

        service.removeSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        verifyNoInteractions(outboxWriter, outboxRelayTrigger);
        verify(conceptMetadataRepository, never()).save(any());
        verify(deleteAuditWriter).localCopy(SNAPSHOT_ID, NKD_IRI, GRAPH, OWNER_IRI);
    }

    @Test
    void load_snapshotNotFound_throws400() {
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.updateSnapshot(CONCEPT_ID, SNAPSHOT_ID))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining("nebyla nalezena");
    }

    @Test
    void load_snapshotBelongsToDifferentConcept_throws400() {
        ConceptMetadataEntity otherOwner = new ConceptMetadataEntity();
        otherOwner.setId(999L);
        otherOwner.setConceptIri("https://example.org/slovnik/jiny/pojem/x");
        snapshot.setOwningConcept(otherOwner);
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));

        assertThatThrownBy(() -> service.updateSnapshot(CONCEPT_ID, SNAPSHOT_ID))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining("nepatří");
        verify(nkdSnapshotService, never()).createOrRefreshSnapshot(any(), anyString(), anyString(), any());
    }
}