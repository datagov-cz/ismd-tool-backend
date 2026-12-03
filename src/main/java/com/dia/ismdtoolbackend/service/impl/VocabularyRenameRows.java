package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.NkdConceptSnapshotRepository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.utility.UtilityMethods;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Moves every Postgres row that names a renamed vocabulary or one of its concepts. */
@Slf4j
@Component
@RequiredArgsConstructor
class VocabularyRenameRows {

    private final OntologyMetadataRepository ontologyMetadataRepository;
    private final ConceptMetadataRepository conceptMetadataRepository;
    private final NkdConceptSnapshotRepository snapshotRepository;
    private final DiagramIriMover diagramIriMover;

    /** The concept's IRI under the new vocabulary IRI; empty when it keeps its own. */
    static Optional<String> movedIri(ConceptMetadataEntity concept, String oldIri, String newIri) {
        return Optional.ofNullable(concept.getConceptIri())
                .flatMap(iri -> OntologyEditor.movedIri(iri, UtilityMethods.ensureNamespaceEndsWithDelimiter(oldIri),
                        UtilityMethods.ensureNamespaceEndsWithDelimiter(newIri)));
    }

    /** Moves and flushes the rows, so a unique constraint refuses here, before any graph is written. */
    OntologyMetadataEntity move(OntologyMetadataEntity vocabulary, String newIri) {
        String oldIri = vocabulary.getGraphName();
        List<ConceptMetadataEntity> concepts = conceptMetadataRepository.findByOntologyMetadataId(vocabulary.getId());
        Map<Long, String> oldIris = new HashMap<>();
        Map<Long, LocalDateTime> before = new HashMap<>();
        Map<String, String> moved = new LinkedHashMap<>();
        for (ConceptMetadataEntity concept : concepts) {
            oldIris.put(concept.getId(), concept.getConceptIri());
            before.put(concept.getId(), concept.getUpdatedAt());
            concept.setGraphName(newIri);
            movedIri(concept, oldIri, newIri).ifPresent(iri -> {
                moved.put(concept.getConceptIri(), iri);
                concept.setConceptIri(iri);
                // A working copy shares its NKD twin's IRI; under a new one it is an ordinary draft.
                if (Boolean.TRUE.equals(concept.getIsPublished())) {
                    concept.setIsPublished(false);
                }
            });
        }
        if (!concepts.isEmpty()) {
            conceptMetadataRepository.saveAll(concepts);
        }
        vocabulary.setGraphName(newIri);
        if (Boolean.TRUE.equals(vocabulary.getIsPublished())) {
            vocabulary.setIsPublished(false);
        }
        OntologyMetadataEntity updated = ontologyMetadataRepository.save(vocabulary);
        ontologyMetadataRepository.flush();

        if (!concepts.isEmpty()) {
            snapshotRepository.findByOwningConceptIdIn(concepts.stream().map(ConceptMetadataEntity::getId).toList())
                    .forEach(snapshot -> snapshot.setGraphName(newIri));
            diagramIriMover.move(moved, UtilityMethods.ensureNamespaceEndsWithDelimiter(oldIri),
                    UtilityMethods.ensureNamespaceEndsWithDelimiter(newIri),
                    updatedAtChanges(vocabulary.getId(), oldIris, before));
        }
        log.info("Moved the rows of vocabulary {} to {}: {} of {} concept IRIs (slug unchanged: {})", oldIri, newIri,
                moved.size(), concepts.size(), vocabulary.getSlug());
        return updated;
    }

    /** What the move did to each concept's {@code updatedAt}, as stored, by the concept's old IRI. */
    private Map<String, DiagramIriMover.UpdatedAt> updatedAtChanges(Long vocabularyId, Map<Long, String> oldIris,
                                                                    Map<Long, LocalDateTime> before) {
        Map<String, DiagramIriMover.UpdatedAt> changes = new HashMap<>();
        conceptMetadataRepository.findStoredUpdatedAt(vocabularyId).forEach(row ->
                changes.put(oldIris.get(row.getId()),
                        new DiagramIriMover.UpdatedAt(before.get(row.getId()), row.getUpdatedAt())));
        return changes;
    }
}
