package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.audit.DeleteAuditWriter;
import com.dia.ismdtoolbackend.controller.dto.LinkSnapshotDto;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.NkdConceptSnapshotEntity;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.outbox.OutboxRelayTrigger;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.NkdConceptSnapshotRepository;
import com.dia.ismdtoolbackend.service.NkdSnapshotEndpointService;
import com.dia.ismdtoolbackend.service.NkdSnapshotService;
import com.dia.ismdtoolbackend.service.snapshot.LinkSnapshotAssembler;
import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.service.snapshot.NkdLookup;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * See {@link NkdSnapshotEndpointService}. Update writes PostgreSQL only; remove also queues the removal of the
 * owner's link to the NKD concept, keyed on the owner like its edits.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class NkdSnapshotEndpointServiceImpl implements NkdSnapshotEndpointService {

    private final NkdConceptSnapshotRepository snapshotRepository;
    private final NkdSnapshotService nkdSnapshotService;
    private final JenaTDB2Repository jenaTDB2Repository;
    private final ConceptMetadataRepository conceptMetadataRepository;
    private final OutboxWriter outboxWriter;
    private final OutboxRelayTrigger outboxRelayTrigger;
    private final NkdSparqlClient nkdSparqlClient;
    private final DeviationResolutionEnricher deviationEnricher;
    private final ConceptWriteTransaction writeTransaction;
    private final DeleteAuditWriter deleteAuditWriter;

    /**
     * NKD first, outside any transaction (the copy and its triples), then the refresh in a bounded one; the
     * deviation's reference labels are resolved after it commits.
     */
    @Override
    public LinkSnapshotDto updateSnapshot(Long conceptId, Long snapshotId) {
        String nkdIri = loadOwnedSnapshot(conceptId, snapshotId).getNkdIri();
        NkdLookup nkd = NkdLookup.prefetchConcepts(nkdSparqlClient, List.of(nkdIri), iri -> true);
        LinkSnapshotDto result = writeTransaction.run(() -> refresh(conceptId, snapshotId, nkd));
        deviationEnricher.enrich(result.getDeviation());
        return result;
    }

    private LinkSnapshotDto refresh(Long conceptId, Long snapshotId, NkdLookup nkd) {
        NkdConceptSnapshotEntity snapshot = loadOwnedSnapshot(conceptId, snapshotId);
        ConceptMetadataEntity owner = snapshot.getOwningConcept();
        // The row exists, so a refresh always returns it; NKD having no such concept is reported, not acted on.
        NkdConceptSnapshotEntity refreshed = nkdSnapshotService.createOrRefreshSnapshot(
                owner, snapshot.getNkdIri(), snapshot.getLinkPredicate(), nkd);
        return LinkSnapshotAssembler.fromFreshDeviation(refreshed, nkdSnapshotService.evaluateDeviation(refreshed, nkd));
    }

    @Override
    @Transactional
    public void removeSnapshot(Long conceptId, Long snapshotId) {
        NkdConceptSnapshotEntity snapshot = loadOwnedSnapshot(conceptId, snapshotId);
        ConceptMetadataEntity owner = snapshot.getOwningConcept();
        String graphName = owner.getGraphName();

        Set<Statement> link = nkdSnapshotService.removeSnapshotAndLink(
                snapshot, ownerOutgoingStatements(graphName, owner.getConceptIri()));
        if (!link.isEmpty()) {
            touchOwner(owner);
            outboxWriter.enqueueUpsert(graphName, owner.getConceptIri(), link, Set.of());
            outboxRelayTrigger.nudgeAfterCommit();
        }
        deleteAuditWriter.localCopy(snapshotId, snapshot.getNkdIri(), graphName, owner.getConceptIri());
        log.info("REMOVE on snapshot {} (owner {}, nkd {}) done", snapshotId, owner.getConceptIri(),
                snapshot.getNkdIri());
    }

    /** Loads the snapshot and asserts it belongs to {@code conceptId} (path/row consistency, not auth). */
    private NkdConceptSnapshotEntity loadOwnedSnapshot(Long conceptId, Long snapshotId) {
        NkdConceptSnapshotEntity snapshot = snapshotRepository.findById(snapshotId)
                .orElseThrow(() -> new OntologyValidationException(
                        "Lokální kopie s id " + snapshotId + " nebyla nalezena."));
        if (snapshot.getOwningConcept() == null || !conceptId.equals(snapshot.getOwningConcept().getId())) {
            throw new OntologyValidationException(
                    "Lokální kopie " + snapshotId + " nepatří k pojmu " + conceptId + ".");
        }
        return snapshot;
    }

    /** Stamp the owner's {@code updatedAt} so the concept row reflects the RDF change just made. */
    private void touchOwner(ConceptMetadataEntity owner) {
        owner.setUpdatedAt(LocalDateTime.now());
        conceptMetadataRepository.save(owner);
    }

    /** All of the owner concept's current outgoing statements in its graph (for unlink triple removal). */
    private Set<Statement> ownerOutgoingStatements(String graphName, String ownerIri) {
        Model model = jenaTDB2Repository.fetchGraph(graphName);
        Set<Statement> out = new HashSet<>();
        Resource ownerRes = model.getResource(ownerIri);
        StmtIterator it = model.listStatements(ownerRes, null, (RDFNode) null);
        try {
            while (it.hasNext()) {
                out.add(it.next());
            }
        } finally {
            it.close();
        }
        return out;
    }
}
