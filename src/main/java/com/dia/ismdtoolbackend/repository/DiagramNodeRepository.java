package com.dia.ismdtoolbackend.repository;

import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;
import com.dia.ismdtoolbackend.entity.DiagramNodeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * Direct node access for callers that address a single layout row rather than going through the whole
 * diagram aggregate. Bulk layout changes still flow through {@code DiagramEntity}'s cascade. Staged
 * edits are not here — see {@code DiagramPendingEditRepository}.
 */
public interface DiagramNodeRepository extends JpaRepository<DiagramNodeEntity, Long> {

    /** All nodes of a diagram (read-side assembly, coverage diff). */
    List<DiagramNodeEntity> findByDiagramId(Long diagramId);

    /** The node referencing a given concept IRI on a diagram, if present (dangling-ref / dedup checks). */
    Optional<DiagramNodeEntity> findByDiagramIdAndConceptIri(Long diagramId, String conceptIri);

    /**
     * The nodes, on any diagram, that name an IRI of the namespace as their concept or a shown or hidden
     * property.
     * A wildcard character in the namespace only widens the match; the caller compares whole IRIs.
     */
    @Query("select n from DiagramNodeEntity n join fetch n.diagram "
            + "where n.conceptIri like concat(:namespace, '%') or n.visiblePropertiesJson like concat('%', :namespace, '%') "
            + "or n.hiddenPropertiesJson like concat('%', :namespace, '%')")
    List<DiagramNodeEntity> findNaming(@Param("namespace") String namespace);
}
