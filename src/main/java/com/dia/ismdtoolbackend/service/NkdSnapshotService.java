package com.dia.ismdtoolbackend.service;

import com.dia.ismdtoolbackend.service.snapshot.NkdLookup;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.NkdConceptSnapshotEntity;
import com.dia.ismdtoolbackend.models.concept.PublishedConceptDeviationModel;
import org.apache.jena.rdf.model.Statement;

import java.util.List;
import java.util.Set;

/**
 * Tracks "local copies" of published NKD concepts that local concepts link to. Centralizes
 * snapshot create/refresh, deviation evaluation, and removal.
 * <p>
 * A copy lives only in PostgreSQL; the graph holds just the owner's link to the NKD concept. The only RDF
 * change is removing that link, which {@link #removeSnapshotAndLink} returns for the caller to queue with
 * the owner's other changes.
 */
public interface NkdSnapshotService {

    /**
     * Creates or refreshes the snapshot for an (owner, NKD IRI) link. Reads NKD only through {@code nkd},
     * which callers fetch before their transaction. A concept NKD no longer has keeps its snapshot, marked
     * {@code CONCEPT_NOT_FOUND_IN_NKD}.
     * @param linkType the logical link type token (see {@code SnapshotLinkType.value()})
     * @return the snapshot, or {@code null} when there is none: NKD has no such concept and none existed
     */
    NkdConceptSnapshotEntity createOrRefreshSnapshot(ConceptMetadataEntity owner, String nkdIri,
                                                     String linkType, NkdLookup nkd);

    /**
     * Compares the stored snapshot against NKD's copy in {@code nkd} and caches the result on the row
     * ({@code lastDeviationStatus} / {@code lastCheckedAt}).
     */
    PublishedConceptDeviationModel evaluateDeviation(NkdConceptSnapshotEntity snapshot, NkdLookup nkd);

    /**
     * The read-path warmer's per-target operation. A snapshot is a frozen copy, so a passive read must
     * never adopt upstream drift: when a row already exists this only RE-EVALUATES deviation (updates
     * {@code lastDeviationStatus} / {@code lastCheckedAt}, never the stored triples), so genuine drift
     * surfaces as {@code HAS_DEVIATIONS} for the user to accept via an explicit update/sync. Only a
     * first-time link (no row yet) materializes the copy. Overwriting an existing copy is reserved for
     * the explicit command paths ({@code updateLocalCopy} / edit reconcile).
     */
    void refreshOrSeedForWarming(ConceptMetadataEntity owner, String nkdIri, String linkType, NkdLookup nkd);

    /**
     * Deletes the snapshot row and returns the owner's link it tracks, for the caller to remove: the triples
     * among {@code ownerOutgoingStatements} with the snapshot's link predicate and the NKD IRI as object.
     * Any other triple of the owner, including another link to the same NKD concept, stays.
     */
    Set<Statement> removeSnapshotAndLink(NkdConceptSnapshotEntity snapshot, Set<Statement> ownerOutgoingStatements);

    /** Deletes the snapshot row only; the owner's triples stay as they are. */
    void removeSnapshot(NkdConceptSnapshotEntity snapshot);

    List<NkdConceptSnapshotEntity> findForConcept(Long conceptId);

    List<NkdConceptSnapshotEntity> findForGraph(String graphName);

    /**
     * Concept-deletion cascade. Deletes the PG snapshot rows owned by the concepts being removed.
     * The copy lives only in PG, so there is nothing to sweep out of TDB2.
     * @param deletedConceptIds the owned concepts being deleted (their PG ids)
     * @param graphName         the graph they belong to
     */
    void cascadeConceptDeletion(List<Long> deletedConceptIds, String graphName);

    /**
     * Whole-ontology deletion cascade. Deletes the PG snapshot rows owned by the ontology's concepts
     * (keyed on the owning-concept FK so a drifted graph_name — see {@link #cascadeConceptDeletion} —
     * can't strand a row and break the cascaded concept DELETE), plus any remaining rows still tagged
     * with the graph.
     * @param conceptIds the ontology's owned concept ids (their PG ids)
     * @param graphName  the ontology graph
     */
    void cascadeGraphDeletion(List<Long> conceptIds, String graphName);
}
