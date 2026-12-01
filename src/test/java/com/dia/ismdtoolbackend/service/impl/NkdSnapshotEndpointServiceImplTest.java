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
import com.dia.ismdtoolbackend.service.snapshot.OwnerChangeSet;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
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

    private static Statement copyLabelStatement() {
        Model m = ModelFactory.createDefaultModel();
        return m.createStatement(m.createResource(NKD_IRI), RDFS.label, "copy");
    }

    @Test
    void update_refreshesAndReturnsDto_withOwnerKeyedFlush() {
        Statement copyLabel = copyLabelStatement();
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        when(nkdSnapshotService.createOrRefreshSnapshot(eq(owner), eq(NKD_IRI),
                eq(SnapshotLinkType.BROADER_CLASS.value()), any(), any()))
                .thenAnswer(inv -> {
                    OwnerChangeSet cs = inv.getArgument(3);
                    cs.toAdd.add(copyLabel);
                    return snapshot;
                });
        when(nkdSnapshotService.evaluateDeviation(eq(snapshot), any()))
                .thenReturn(PublishedConceptDeviationModel.builder().status(DeviationStatus.HAS_DEVIATIONS).build());

        LinkSnapshotDto dto = service.updateSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        assertThat(dto.getStatus()).isEqualTo(DeviationStatus.HAS_DEVIATIONS);
        // C1: flush is one upsert keyed on the OWNER IRI, never the nkdIri, carrying the change set.
        FlushedDelta delta = capturedFlush();
        assertThat(delta.removed()).isEmpty();
        assertThat(delta.added()).containsExactly(copyLabel);
        verify(outboxRelayTrigger).nudgeAfterCommit();
    }

    /** NKD is read before the transaction opens; the deviation's labels are resolved after it commits. */
    @Test
    void update_readsNkdBeforeTheTransaction_andEnrichesAfterCommit() {
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        when(nkdSparqlClient.fetchPublishedConceptWithScheme(NKD_IRI)).thenAnswer(inv -> {
            org.mockito.Mockito.verifyNoInteractions(txManager);
            return Optional.empty();
        });
        when(nkdSnapshotService.createOrRefreshSnapshot(eq(owner), eq(NKD_IRI), anyString(), any(), any()))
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

    @Test
    void update_nkdGone_cascadesUpstreamDeletion_removesLink() {
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        // Service returns null = NKD confirmed gone; it folded copy-removal into the change set.
        when(nkdSnapshotService.createOrRefreshSnapshot(eq(owner), eq(NKD_IRI), anyString(), any(), any()))
                .thenReturn(null);
        // Owner graph contains the link triple owner -> nkdIri, which the cascade must remove,
        // next to owner statements and another subject's link that must stay.
        Model g = ModelFactory.createDefaultModel();
        Resource ownerRes = g.getResource(OWNER_IRI);
        Statement link = g.createStatement(ownerRes, RDFS.subClassOf, g.getResource(NKD_IRI));
        g.add(link);
        g.add(ownerRes, RDFS.label, "Budova");
        g.add(ownerRes, RDFS.subClassOf, g.getResource(NKD_IRI + "-jiny"));
        g.add(g.getResource(GRAPH + "/pojem/jiny"), RDFS.subClassOf, g.getResource(NKD_IRI));
        when(jenaTDB2Repository.fetchGraph(GRAPH)).thenReturn(g);

        LinkSnapshotDto dto = service.updateSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        assertThat(dto.getStatus()).isEqualTo(DeviationStatus.CONCEPT_NOT_FOUND_IN_NKD);
        // Deviation is NOT evaluated for a gone concept (no live compare).
        verify(nkdSnapshotService, never()).evaluateDeviation(any(), any());
        // Only the owner→nkdIri link is removed, in the owner-keyed flush.
        FlushedDelta delta = capturedFlush();
        assertThat(delta.removed()).containsExactly(link);
        assertThat(delta.added()).isEmpty();
    }

    @Test
    void remove_unlinksViaOwnerAggregate() {
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        Model g = ModelFactory.createDefaultModel();
        g.add(g.getResource(OWNER_IRI), org.apache.jena.vocabulary.RDFS.subClassOf, g.getResource(NKD_IRI));
        when(jenaTDB2Repository.fetchGraph(GRAPH)).thenReturn(g);
        // removeSnapshotAndLink contributes to the passed change set so the flush actually fires.

        service.removeSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        verify(nkdSnapshotService).removeSnapshotAndLink(eq(snapshot), any(), any());
        verify(deleteAuditWriter).localCopy(SNAPSHOT_ID, NKD_IRI, GRAPH, OWNER_IRI);
    }

    // ---- M4: the owner's stale-base fingerprint must move with its RDF ---------------------------
    // `concepts.updated_at` is what a staged diagram overlay is validated against (STALE_BASE). These
    // paths mutate owner RDF, so leaving the column frozen makes the guard silently miss the change —
    // and every SnapshotLinkType maps onto a stageable overlay field, so the collision is reachable.

    @Test
    void update_stampsOwnerUpdatedAt_whenRdfActuallyChanged() {
        LocalDateTime before = LocalDateTime.now().minusDays(1);
        owner.setUpdatedAt(before);
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        Statement copyLabel = copyLabelStatement();
        when(nkdSnapshotService.createOrRefreshSnapshot(eq(owner), eq(NKD_IRI), anyString(), any(), any()))
                .thenAnswer(inv -> {
                    OwnerChangeSet cs = inv.getArgument(3);
                    cs.toAdd.add(copyLabel);
                    return snapshot;
                });
        when(nkdSnapshotService.evaluateDeviation(eq(snapshot), any()))
                .thenReturn(PublishedConceptDeviationModel.builder().status(DeviationStatus.HAS_DEVIATIONS).build());

        service.updateSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        // The RDF delta was enqueued AND the fingerprint moved with it — the two must not diverge.
        assertThat(capturedFlush().added()).containsExactly(copyLabel);
        verify(conceptMetadataRepository).save(owner);
        assertThat(owner.getUpdatedAt()).isAfter(before);
    }

    @Test
    void remove_stampsOwnerUpdatedAt() {
        LocalDateTime before = LocalDateTime.now().minusDays(1);
        owner.setUpdatedAt(before);
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        Model g = ModelFactory.createDefaultModel();
        g.add(g.getResource(OWNER_IRI), org.apache.jena.vocabulary.RDFS.subClassOf, g.getResource(NKD_IRI));
        when(jenaTDB2Repository.fetchGraph(GRAPH)).thenReturn(g);
        // The service contributes the unlink triple to the change set, so the flush actually fires.
        org.mockito.Mockito.doAnswer(inv -> {
            OwnerChangeSet cs = inv.getArgument(2);
            cs.toRemove.add(g.listStatements().next());
            return null;
        }).when(nkdSnapshotService).removeSnapshotAndLink(eq(snapshot), any(), any());

        service.removeSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        verify(conceptMetadataRepository).save(owner);
        assertThat(owner.getUpdatedAt()).isAfter(before);
    }

    /** No RDF delta → no stamp. The fingerprint tracks real changes, not every call. */
    @Test
    void update_noDelta_leavesOwnerUpdatedAtAlone() {
        LocalDateTime before = LocalDateTime.now().minusDays(1);
        owner.setUpdatedAt(before);
        when(snapshotRepository.findById(SNAPSHOT_ID)).thenReturn(Optional.of(snapshot));
        // Refresh yields no change-set entries at all.
        when(nkdSnapshotService.createOrRefreshSnapshot(eq(owner), eq(NKD_IRI), anyString(), any(), any()))
                .thenReturn(snapshot);
        when(nkdSnapshotService.evaluateDeviation(eq(snapshot), any()))
                .thenReturn(PublishedConceptDeviationModel.builder().status(DeviationStatus.NO_DEVIATION).build());

        service.updateSnapshot(CONCEPT_ID, SNAPSHOT_ID);

        verify(outboxWriter, never()).enqueueUpsert(anyString(), anyString(), any(), any());
        verify(conceptMetadataRepository, never()).save(any());
        assertThat(owner.getUpdatedAt()).isEqualTo(before);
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
        verify(nkdSnapshotService, never()).createOrRefreshSnapshot(any(), anyString(), anyString(), any(), any());
    }
}