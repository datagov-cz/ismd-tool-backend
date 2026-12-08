package com.dia.ismdtoolbackend.entity;

import com.dia.ismdtoolbackend.models.diagram.DiagramJson;
import com.dia.ismdtoolbackend.enums.DiagramNodeBacking;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * One node on a diagram canvas: a position for a materialized ISMD concept ({@link #conceptIri}). Layout
 * only — a row means the concept is on the canvas. Staged structural edits live in
 * {@link DiagramPendingEditEntity}. See {@code docs/DIAGRAM_LAYER.md}.
 */
@Entity
@Table(name = "diagram_nodes")
@NoArgsConstructor
@Getter
@Setter
@Slf4j
public class DiagramNodeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "diagram_id", nullable = false)
    private DiagramEntity diagram;

    @Column(name = "backing", nullable = false)
    @Enumerated(EnumType.STRING)
    private DiagramNodeBacking backing = DiagramNodeBacking.ISMD_CONCEPT;

    /** The referenced concept's IRI; always set. */
    @Column(name = "concept_iri", length = 1024, nullable = false)
    private String conceptIri;

    @Column(name = "pos_x", nullable = false)
    private Double posX;

    @Column(name = "pos_y", nullable = false)
    private Double posY;

    /** Group node rendered collapsed; round-trips through the layout save and the read. */
    @Column(name = "collapsed", nullable = false)
    private boolean collapsed = false;

    /** Parent node id for grouping (ReactFlow {@code parentId}); null for a top-level node. */
    @Column(name = "parent_node_id")
    private Long parentNodeId;

    /** Serialized IRI list of the VLASTNOST rows this class cell last rendered; keeps deleted ones visible. */
    @Column(name = "visible_properties_json", columnDefinition = "text")
    private String visiblePropertiesJson;

    /** Serialized IRI list of the VLASTNOSTi the user removed from this class cell; null when none. */
    @Column(name = "hidden_properties_json", columnDefinition = "text")
    private String hiddenPropertiesJson;

    /**
     * The node references a concept outside the diagram's ontology graph, placed for context and rendered
     * read-only. The write path derives it both ways, and no overlay may target such a concept.
     */
    @Column(name = "is_foreign", nullable = false)
    private boolean isForeign = false;

    @PrePersist
    @PreUpdate
    private void validateNodeInvariant() {
        if (backing == null) {
            throw new IllegalStateException("Diagram node backing must be set");
        }
        if (conceptIri == null) {
            throw new IllegalStateException(
                    "Diagram node must carry a conceptIri (id=" + id + ")");
        }
    }

    private static final TypeReference<List<String>> IRI_LIST = new TypeReference<>() {
    };

    /**
     * Parsed {@link #visiblePropertiesJson}, memoized against the exact string it was parsed from. The
     * getter is called once per node per read and the column does not change under a loaded entity, but
     * keying on the source string means a JPA reload or a {@code setVisibleProperties} still re-parses
     * rather than serving a stale list. Transient: never persisted, and not part of entity state.
     */
    @Transient
    private String parsedFrom;
    @Transient
    private List<String> parsedVisibleProperties;

    /**
     * The property IRIs this class cell last rendered, empty on absent or malformed JSON. Live rows come from
     * each property's domain; this list only keeps a deleted property visible as a stale row.
     */
    public List<String> getVisibleProperties() {
        if (visiblePropertiesJson == null || visiblePropertiesJson.isBlank()) {
            return List.of();
        }
        if (parsedVisibleProperties != null && visiblePropertiesJson.equals(parsedFrom)) {
            return parsedVisibleProperties;
        }
        List<String> parsed = parseIris(visiblePropertiesJson, "visible");
        parsedVisibleProperties = parsed;
        parsedFrom = visiblePropertiesJson;
        return parsed;
    }

    /** Stores the rendered property IRIs; null or empty clears the column. */
    public void setVisibleProperties(List<String> properties) {
        parsedVisibleProperties = null;
        parsedFrom = null;
        this.visiblePropertiesJson = serializeIris(properties, "visible");
    }

    /**
     * The property IRIs removed from this class cell, empty on absent or malformed JSON. Such a property
     * renders no row here while its domain stays this class.
     */
    public List<String> getHiddenProperties() {
        if (hiddenPropertiesJson == null || hiddenPropertiesJson.isBlank()) {
            return List.of();
        }
        return parseIris(hiddenPropertiesJson, "hidden");
    }

    /** Stores the removed property IRIs; null or empty clears the column. */
    public void setHiddenProperties(List<String> properties) {
        this.hiddenPropertiesJson = serializeIris(properties, "hidden");
    }

    private List<String> parseIris(String json, String which) {
        try {
            return List.copyOf(DiagramJson.MAPPER.readValue(json, IRI_LIST));
        } catch (JacksonException e) {
            log.error("Failed to deserialize {}-properties JSON for diagram node id={}", which, id, e);
            return List.of();
        }
    }

    private String serializeIris(List<String> iris, String which) {
        if (iris == null || iris.isEmpty()) {
            return null;
        }
        try {
            return DiagramJson.MAPPER.writeValueAsString(iris);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(
                    "Failed to serialize " + which + " properties for diagram node id=" + id, e);
        }
    }
}
