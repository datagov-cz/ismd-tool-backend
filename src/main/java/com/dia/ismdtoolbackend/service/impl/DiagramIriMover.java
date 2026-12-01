package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.entity.DiagramEdgeEntity;
import com.dia.ismdtoolbackend.entity.DiagramEntity;
import com.dia.ismdtoolbackend.entity.DiagramNodeEntity;
import com.dia.ismdtoolbackend.entity.DiagramPendingEditEntity;
import com.dia.ismdtoolbackend.models.diagram.DiagramPendingEdit;
import com.dia.ismdtoolbackend.repository.DiagramEdgeRepository;
import com.dia.ismdtoolbackend.repository.DiagramNodeRepository;
import com.dia.ismdtoolbackend.repository.DiagramPendingEditRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Rewrites the concept IRIs that diagrams hold after concepts move: nodes, edges and staged edits, on every
 * diagram, since another vocabulary's canvas may place these concepts too. A changed diagram gets a new version,
 * so a canvas opened before the move cannot save the old IRIs back.
 */
@Component
@RequiredArgsConstructor
class DiagramIriMover {

    private final DiagramNodeRepository nodeRepository;
    private final DiagramEdgeRepository edgeRepository;
    private final DiagramPendingEditRepository pendingEditRepository;

    /** A concept's {@code updatedAt} before and after the move. */
    record UpdatedAt(LocalDateTime before, LocalDateTime after) {
    }

    /**
     * @param moved        old IRI to new IRI
     * @param oldNamespace the namespace every moved IRI starts with
     * @param updatedAt    by old IRI, of every concept whose row the move wrote
     */
    void move(Map<String, String> moved, String oldNamespace, Map<String, UpdatedAt> updatedAt) {
        Set<DiagramEntity> changed = new HashSet<>();
        for (DiagramNodeEntity node : nodeRepository.findNaming(oldNamespace)) {
            if (moveNode(node, moved)) {
                changed.add(node.getDiagram());
            }
        }
        for (DiagramEdgeEntity edge : edgeRepository.findNaming(oldNamespace)) {
            if (moveEdge(edge, moved)) {
                changed.add(edge.getDiagram());
            }
        }
        for (DiagramPendingEditEntity row : pendingEditRepository.findNaming(oldNamespace, updatedAt.keySet())) {
            if (moveStagedEdit(row, moved, updatedAt)) {
                changed.add(row.getDiagram());
            }
        }
        changed.forEach(DiagramEntity::touch);
    }

    private static boolean moveNode(DiagramNodeEntity node, Map<String, String> moved) {
        String iri = iri(node.getConceptIri(), moved);
        List<String> properties = iris(node.getVisibleProperties(), moved);
        boolean iriChanges = !iri.equals(node.getConceptIri());
        boolean propertiesChange = !properties.equals(node.getVisibleProperties());
        node.setConceptIri(iri);
        if (propertiesChange) {
            node.setVisibleProperties(properties);
        }
        return iriChanges || propertiesChange;
    }

    private static boolean moveEdge(DiagramEdgeEntity edge, Map<String, String> moved) {
        String key = edgeKey(edge.getEdgeKey(), moved);
        String source = iri(edge.getLastKnownSource(), moved);
        String target = iri(edge.getLastKnownTarget(), moved);
        boolean changes = !key.equals(edge.getEdgeKey()) || !Objects.equals(source, edge.getLastKnownSource())
                || !Objects.equals(target, edge.getLastKnownTarget());
        edge.setEdgeKey(key);
        edge.setLastKnownSource(source);
        edge.setLastKnownTarget(target);
        return changes;
    }

    /** A VZTAH's IRI, or {@code edge|KIND|source|target}. */
    private static String edgeKey(String key, Map<String, String> moved) {
        if (!key.startsWith(DiagramContentResolver.COMPOSITE_ID_PREFIX)) {
            return iri(key, moved);
        }
        String[] parts = key.split("\\|", 4);
        return parts.length < 4 ? key
                : String.join("|", parts[0], parts[1], iri(parts[2], moved), iri(parts[3], moved));
    }

    private static boolean moveStagedEdit(DiagramPendingEditEntity row, Map<String, String> moved,
                                          Map<String, UpdatedAt> updatedAt) {
        DiagramPendingEdit edit = row.getPendingEdit();
        if (edit == null) {
            return false;
        }
        String json = row.getPendingEditJson();
        String conceptIri = row.getConceptIri();
        // The move changed the row's updatedAt, not the concept: an edit that was current stays current.
        UpdatedAt change = updatedAt.get(conceptIri);
        if (change != null && change.before() != null && change.before().equals(edit.getBaseUpdatedAt())) {
            edit.setBaseUpdatedAt(change.after());
            row.setBaseUpdatedAt(change.after());
        }
        edit.setDomain(iri(edit.getDomain(), moved));
        edit.setRange(iri(edit.getRange(), moved));
        edit.setBroaderConcept(iris(edit.getBroaderConcept(), moved));
        edit.setExactMatch(iris(edit.getExactMatch(), moved));
        DiagramPendingEdit.ConvertToHierarchy convert = edit.getConvertToHierarchy();
        if (convert != null) {
            convert.setAddBroaderOn(iri(convert.getAddBroaderOn(), moved));
            convert.setBroader(iri(convert.getBroader(), moved));
        }
        row.setConceptIri(iri(conceptIri, moved));
        row.setPendingEdit(edit);
        return !json.equals(row.getPendingEditJson()) || !conceptIri.equals(row.getConceptIri());
    }

    private static List<String> iris(List<String> iris, Map<String, String> moved) {
        return iris == null ? null : iris.stream().map(iri -> iri(iri, moved)).toList();
    }

    private static String iri(String iri, Map<String, String> moved) {
        return iri == null ? null : moved.getOrDefault(iri, iri);
    }
}
