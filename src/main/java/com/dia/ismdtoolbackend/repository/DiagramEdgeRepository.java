package com.dia.ismdtoolbackend.repository;

import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;
import com.dia.ismdtoolbackend.entity.DiagramEdgeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * Direct access to the persisted edge waypoints. An edge's existence, kind and endpoints are derived on
 * read from {@code live ⊕ overlay}, so a row here records only the geometry of the edge it is keyed to.
 */
public interface DiagramEdgeRepository extends JpaRepository<DiagramEdgeEntity, Long> {

    /** All persisted waypoint rows of a diagram (read-side assembly). */
    List<DiagramEdgeEntity> findByDiagramId(Long diagramId);

    /**
     * The edges, on any diagram, that name an IRI of the namespace in their key or last known ends.
     * A wildcard character in the namespace only widens the match; the caller compares whole IRIs.
     */
    @Query("select e from DiagramEdgeEntity e join fetch e.diagram where e.edgeKey like concat('%', :namespace, '%') "
            + "or e.lastKnownSource like concat(:namespace, '%') or e.lastKnownTarget like concat(:namespace, '%')")
    List<DiagramEdgeEntity> findNaming(@Param("namespace") String namespace);
}
