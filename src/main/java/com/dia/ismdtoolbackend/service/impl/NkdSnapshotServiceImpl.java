package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.service.snapshot.NkdLookup;
import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.controller.dto.NkdConceptRefDto;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.NkdConceptSnapshotEntity;
import com.dia.ismdtoolbackend.enums.SnapshotLinkType;
import com.dia.ismdtoolbackend.enums.SnapshotOrigin;
import com.dia.ismdtoolbackend.models.OntologyDetailModel.ConceptDetailModel;
import com.dia.ismdtoolbackend.models.concept.PublishedConceptDeviationModel;
import com.dia.ismdtoolbackend.models.concept.PublishedConceptDeviationModel.DeviationStatus;
import com.dia.ismdtoolbackend.repository.NkdConceptSnapshotRepository;
import com.dia.ismdtoolbackend.service.NkdSnapshotService;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.utility.published.NkdSnapshotMaterializer;
import com.dia.ismdtoolbackend.utility.security.SparqlIriValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Statement;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * See {@link NkdSnapshotService}.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class NkdSnapshotServiceImpl implements NkdSnapshotService {

    private final NkdConceptSnapshotRepository snapshotRepository;
    private final NkdSnapshotMaterializer materializer;
    private final ConceptDeviationComparator conceptDeviationComparator;

    @Override
    @Transactional
    public NkdConceptSnapshotEntity createOrRefreshSnapshot(ConceptMetadataEntity owner, String nkdIri,
                                                            String linkType, NkdLookup nkd) {
        if (!SnapshotLinkType.isAllowed(linkType)) {
            throw new OntologyValidationException("Odkaz na publikovaný pojem NKD je povolen jen pro "
                    + java.util.Arrays.toString(SnapshotLinkType.values()) + ", ne pro '" + linkType + "'.");
        }
        if (!SparqlIriValidator.isSafeHttpIri(nkdIri)) {
            throw new OntologyValidationException("Neplatné IRI pojmu NKD: " + nkdIri);
        }

        String graphName = owner.getGraphName();
        Optional<NkdConceptSnapshotEntity> existingOpt =
                snapshotRepository.findByOwningConceptIdAndNkdIri(owner.getId(), nkdIri);

        // Outage (unreachable) vs confirmed-absent (reachable, returns nothing) are different: an outage
        // must leave the existing snapshot intact and not roll back the edit, whereas a confirmed-absent
        // concept means the link target is gone upstream and the tracked copy should be removed.
        Optional<NkdLookup.Fetched> fetched = nkd.concept(nkdIri);
        if (fetched.isEmpty()) {
            log.warn("NKD copy of {} not available — skipping, existing snapshot kept", nkdIri);
            return existingOpt.orElse(null);
        }
        Optional<NkdSparqlClient.PublishedConcept> publishedOpt = fetched.get().published();
        if (publishedOpt.isEmpty()) {
            // Reported, not removed: the copy and the owner's link stay until the user removes them.
            existingOpt.ifPresent(existing -> {
                existing.setLastDeviationStatus(DeviationStatus.CONCEPT_NOT_FOUND_IN_NKD);
                existing.setLastCheckedAt(Instant.now());
                snapshotRepository.save(existing);
            });
            log.info("NKD has no concept {} — no snapshot created, an existing one is kept", nkdIri);
            return existingOpt.orElse(null);
        }

        Optional<Model> rawOpt = fetched.get().raw();
        if (rawOpt.isEmpty()) {
            log.warn("NKD concept {} resolved but raw triples unavailable — skipping materialization", nkdIri);
            return existingOpt.orElse(null);
        }

        Set<Statement> newTriples = materializer.materialize(rawOpt.get(), nkdIri, owner.getConceptIri());

        NkdConceptSnapshotEntity snapshot = existingOpt.orElseGet(() -> {
            NkdConceptSnapshotEntity fresh = new NkdConceptSnapshotEntity();
            fresh.setOwningConcept(owner);
            fresh.setNkdIri(nkdIri);
            fresh.setOrigin(SnapshotOrigin.LINK_TARGET);
            return fresh;
        });

        Instant now = Instant.now();
        snapshot.setGraphName(graphName);
        snapshot.setLinkPredicate(linkType);
        snapshot.setSnapshot(publishedOpt.get().detail());
        snapshot.setMaterializedTriples(materializer.toNTriples(newTriples));
        snapshot.setSnapshotAt(now);
        snapshot.setLastDeviationStatus(DeviationStatus.NO_DEVIATION);
        snapshot.setLastCheckedAt(now);

        NkdConceptSnapshotEntity saved = snapshotRepository.save(snapshot);
        log.debug("Snapshotted NKD copy {} for owner {} ({} triples)", nkdIri, owner.getConceptIri(), newTriples.size());
        return saved;
    }

    @Override
    @Transactional
    public void refreshOrSeedForWarming(ConceptMetadataEntity owner, String nkdIri, String linkType,
                                        NkdLookup nkd) {
        Optional<NkdConceptSnapshotEntity> existingOpt =
                snapshotRepository.findByOwningConceptIdAndNkdIri(owner.getId(), nkdIri);
        if (existingOpt.isPresent()) {
            // A copy already exists — a read must not overwrite it. Re-evaluate only, so upstream drift
            // surfaces as HAS_DEVIATIONS instead of being silently adopted (and NO_DEVIATION-by-construction).
            evaluateDeviation(existingOpt.get(), nkd);
            return;
        }
        // First time this link is seen: no frozen copy exists yet, so materialize it.
        createOrRefreshSnapshot(owner, nkdIri, linkType, nkd);
    }

    @Override
    @Transactional
    public PublishedConceptDeviationModel evaluateDeviation(NkdConceptSnapshotEntity snapshot, NkdLookup nkd) {
        PublishedConceptDeviationModel result = computeDeviation(snapshot, nkd);
        snapshot.setLastDeviationStatus(result.getStatus());
        snapshot.setLastCheckedAt(Instant.now());
        snapshotRepository.save(snapshot);
        return result;
    }

    private PublishedConceptDeviationModel computeDeviation(NkdConceptSnapshotEntity snapshot, NkdLookup nkd) {
        ConceptDetailModel local = snapshot.getSnapshot();
        if (local == null) {
            return error(snapshot, DeviationStatus.QUERY_ERROR, "Uložená kopie pojmu není dostupná.");
        }
        Optional<NkdLookup.Fetched> fetched = nkd.concept(snapshot.getNkdIri());
        if (fetched.isEmpty()) {
            return error(snapshot, DeviationStatus.ENDPOINT_UNAVAILABLE, "NKD není momentálně dostupná.");
        }
        if (fetched.get().published().isEmpty()) {
            return error(snapshot, DeviationStatus.CONCEPT_NOT_FOUND_IN_NKD, "Pojem v NKD nebyl nalezen.");
        }
        try {
            // LINK_TARGET: the stored copy is compared against the foreign NKD concept it was copied from.
            return conceptDeviationComparator.compareConceptDetails(
                    local, fetched.get().published().get().detail(), snapshot.getOrigin(), snapshot.getNkdIri());
        } catch (Exception e) {
            // Not an upstream outage: a bug or bad stored data. QUERY_ERROR keeps the comparison untrusted
            // without blaming NKD for a fault on our side.
            log.error("Deviation check failed for snapshot {}: {}", snapshot.getNkdIri(), e.getMessage(), e);
            return error(snapshot, DeviationStatus.QUERY_ERROR, "Porovnání s NKD se nezdařilo.");
        }
    }

    @Override
    @Transactional
    public Set<Statement> removeSnapshotAndLink(NkdConceptSnapshotEntity snapshot,
                                                Set<Statement> ownerOutgoingStatements) {
        String nkdIri = snapshot.getNkdIri();
        Set<Statement> link = new HashSet<>();
        Optional<SnapshotLinkType> linkType = SnapshotLinkType.fromValue(snapshot.getLinkPredicate());
        if (linkType.isEmpty()) {
            log.warn("Snapshot {} has unknown link type '{}'; its row is removed, the owner's triples are kept",
                    snapshot.getId(), snapshot.getLinkPredicate());
        } else if (ownerOutgoingStatements != null) {
            for (Statement stmt : ownerOutgoingStatements) {
                RDFNode object = stmt.getObject();
                if (stmt.getPredicate().equals(linkType.get().predicate())
                        && object.isURIResource() && object.asResource().getURI().equals(nkdIri)) {
                    link.add(stmt);
                }
            }
        }
        removeSnapshot(snapshot);
        return link;
    }

    @Override
    @Transactional
    public void removeSnapshot(NkdConceptSnapshotEntity snapshot) {
        snapshotRepository.delete(snapshot);
        log.debug("Removed snapshot row for NKD copy {} (owner {})",
                snapshot.getNkdIri(), snapshot.getOwningConcept().getConceptIri());
    }

    @Override
    @Transactional
    public void cascadeConceptDeletion(List<Long> deletedConceptIds, String graphName) {
        if (deletedConceptIds == null || deletedConceptIds.isEmpty()) {
            return;
        }
        // Key on the owning-concept FK alone. The denormalized graph_name drifts on ontology rename
        // (concepts move to the new graph, snapshots keep the old one), so filtering by graphName would
        // strand rows and the concept DELETE would hit fk_nkd_snapshot_owning_concept.
        List<NkdConceptSnapshotEntity> rows = snapshotRepository.findByOwningConceptIdIn(deletedConceptIds);
        if (rows.isEmpty()) {
            return;
        }
        snapshotRepository.deleteAll(rows);
        log.debug("Concept-deletion cascade: removed {} snapshot row(s) for {} concept(s)",
                rows.size(), deletedConceptIds.size());
    }

    @Override
    @Transactional
    public void cascadeGraphDeletion(List<Long> conceptIds, String graphName) {
        // By owner only, which every row has: a row whose graph_name lags a rename may name this graph and
        // belong to another vocabulary's concept.
        if (conceptIds == null || conceptIds.isEmpty()) {
            return;
        }
        List<NkdConceptSnapshotEntity> toDelete = snapshotRepository.findByOwningConceptIdIn(conceptIds);
        if (toDelete.isEmpty()) {
            return;
        }
        snapshotRepository.deleteAll(toDelete);
        log.debug("Ontology-deletion cascade: removed {} snapshot row(s) for graph {}", toDelete.size(), graphName);
    }

    @Override
    @Transactional(readOnly = true)
    public List<NkdConceptSnapshotEntity> findForConcept(Long conceptId) {
        return snapshotRepository.findByOwningConceptId(conceptId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<NkdConceptSnapshotEntity> findForGraph(String graphName) {
        return snapshotRepository.findByGraphName(graphName);
    }

    /**
     * An error envelope still carries {@code origin}/{@code source}: the comparison failed, but which case
     * this is and what it points at are known, and the FE needs both to render the card.
     */
    private static PublishedConceptDeviationModel error(NkdConceptSnapshotEntity snapshot,
                                                        DeviationStatus status, String message) {
        return PublishedConceptDeviationModel.builder()
                .status(status)
                .errorMessage(message)
                .origin(snapshot.getOrigin())
                .source(NkdConceptRefDto.builder().iri(snapshot.getNkdIri()).build())
                .build();
    }
}
