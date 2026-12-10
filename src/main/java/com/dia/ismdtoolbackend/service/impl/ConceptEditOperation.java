package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.exception.EditConflictException;
import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.utility.validation.ConceptInputView;
import com.dia.ismdtoolbackend.service.snapshot.NkdLookup;
import com.dia.ismdtoolbackend.exception.RdfDataMissingException;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.models.concept.ConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ConceptMetadataModel;
import com.dia.ismdtoolbackend.ofn.OfnWriteGate;
import com.dia.ismdtoolbackend.mapper.ConceptMetadataMapper;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.service.snapshot.OwnerChangeSet;
import com.dia.ismdtoolbackend.utility.creator.ConceptMetadataFactory;
import com.dia.ismdtoolbackend.outbox.OutboxRelayTrigger;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.utility.validation.ConceptIriNormalizer;
import com.dia.ismdtoolbackend.utility.editor.ConceptEditor;
import com.dia.ismdtoolbackend.utility.validation.ConceptNamespaceRule;
import com.dia.ismdtoolbackend.utility.validation.StoredLengthRule;
import com.dia.ismdtoolbackend.rename.RenameCause;
import com.dia.ismdtoolbackend.rename.RenameEventWriter;
import com.dia.ismdtoolbackend.rename.RenamedEntityType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.SKOS;
import com.dia.ismdtoolbackend.utility.validation.ConceptInputValidator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Edits a concept: applies the edit to its graph, reconciles NKD links, queues the delta and updates metadata. */
@Slf4j
@Component
@RequiredArgsConstructor
class ConceptEditOperation {

    private final ConceptMetadataRepository conceptMetadataRepository;
    private final JenaTDB2Repository jenaTDB2Repository;
    private final MetadataTouchService metadataTouchService;
    private final ConceptMetadataMapper conceptMetadataMapper;
    private final ConceptEditor conceptEditor;
    private final OutboxWriter outboxWriter;
    private final OutboxRelayTrigger outboxRelayTrigger;
    private final ConceptAccessGuard accessGuard;
    private final InitialGraphGuard initialGraphGuard;
    private final NkdLinkReconciler nkdLinkReconciler;
    private final OfnWriteGate ofnWriteGate;
    private final DiagramIriMover diagramIriMover;
    private final RenamedIriReferences renamedIriReferences;

    static final String CONFLICT_MESSAGE =
            "Pojem mezitím uložil někdo jiný (nebo jiná karta). Načtěte jej znovu a změny proveďte znovu.";

    ConceptMetadataModel editConcept(Long conceptId, ConceptEditModel conceptEditModel) {
        return editConcept(conceptId, conceptEditModel, nkdLinkReconciler.live());
    }

    /**
     * The NKD answers this edit's link reconcile will need, fetched now. Runs before the edit's transaction,
     * so NKD latency or an outage never holds the row lock or a database connection; a failure here only
     * makes the reconcile skip what it could not learn.
     *
     * <p>Covers the IRIs the edit names and the concept's current link targets: a field the edit leaves null
     * keeps its stored value (sync and diagram edits carry only some fields), and the reconcile checks it too.
     */
    NkdLookup prefetchNkd(Long conceptId, ConceptEditModel conceptEditModel) {
        accessGuard.assertCanModify(conceptId);
        ConceptIriNormalizer.normalize(conceptEditModel);
        Optional<ConceptMetadataEntity> metadata = conceptMetadataRepository.findById(conceptId);
        if (metadata.isEmpty()) {
            return NkdLookup.none();   // the edit itself reports the missing row
        }
        ConceptInputView view = ConceptInputView.of(conceptEditModel);
        List<String> referenced = new java.util.ArrayList<>(
                jenaTDB2Repository.fetchLinkTargets(metadata.get().getConceptIri(), metadata.get().getGraphName()));
        if (view != null) {
            view.references().values().forEach(referenced::addAll);
            if (view.exactMatch() != null) {
                referenced.addAll(view.exactMatch());
            }
        }
        if (conceptEditModel instanceof com.dia.ismdtoolbackend.models.concept.PropertyConceptEditModel property) {
            referenced.add(property.getDataType());
        }
        return nkdLinkReconciler.prefetch(metadata.get().getGraphName(), referenced);
    }

    /** The edit, reading NKD only through {@code nkd}. */
    ConceptMetadataModel editConcept(Long conceptId, ConceptEditModel conceptEditModel, NkdLookup nkd) {
        accessGuard.assertCanModify(conceptId);
        // A rename relocates the conceptIri, which for a working copy IS its NKD twin's IRI, so it severs the
        // working copy to a draft. The sync path passes false: it keeps the IRI and owns its sever decision.
        return editConcept(conceptId, conceptEditModel, true, nkd);
    }

    // The sync path calls this with severWorkingCopyOnRename=false, which also keeps the IRI.
    ConceptMetadataModel editConcept(Long conceptId, ConceptEditModel conceptEditModel,
                                     boolean severWorkingCopyOnRename) {
        return editConcept(conceptId, conceptEditModel, severWorkingCopyOnRename, nkdLinkReconciler.live());
    }

    ConceptMetadataModel editConcept(Long conceptId, ConceptEditModel conceptEditModel,
                                     boolean severWorkingCopyOnRename, NkdLookup nkd) {
        log.info("Editing concept: ID={}, type={}",
                conceptId, conceptEditModel.getConceptType());

        ConceptIriNormalizer.normalize(conceptEditModel);

        // Take a row lock FIRST so two concurrent edits of the same concept are
        // serialized — see ConceptMetadataRepository.findWithLockById. The lock must be the first DB
        // read of the critical section (read graph → compute delta → enqueue), so it spans the whole
        // window in which a concurrent edit could enqueue an out-of-order same-aggregate outbox row.
        ConceptMetadataEntity metadata = accessGuard.fetchAndValidateMetadata(conceptId, true);
        EditConflictException.requireRevision(conceptEditModel.getExpectedRevision(),
                () -> conceptMetadataRepository.findRevisionById(conceptId), CONFLICT_MESSAGE);
        String graphName = metadata.getGraphName();
        initialGraphGuard.requireInitialGraphApplied(graphName);

        Model model = fetchAndValidateGraph(graphName);
        validateConceptInGraph(metadata.getConceptIri(), graphName, model);
        // Read before the editor applies its delta to the model.
        Set<String> alreadyReferenced = ConceptInputValidator.referencedBy(model.getResource(metadata.getConceptIri()));

        // Aggregate key = the PRE-EDIT IRI (metadata.getConceptIri() before the reconcile mutates it),
        // NOT the new IRI. A createConcept keys on the concept's IRI; this concept's pre-edit IRI equals
        // that same IRI, so a create and a subsequent rename share an aggregate and the per-aggregate
        // ordering gate relates them (the rename's DELETE of old-IRI triples can never apply before the
        // create's INSERT of them). Keying on the NEW IRI would make them different aggregates and reopen
        // the create→rename inversion (review #4 / M1).
        String aggregateIri = metadata.getConceptIri();
        String nameBefore = metadata.getConceptName();

        // The sync path keeps the IRI: it is the twin's.
        ConceptEditor.EditResult editResult = performConceptEdit(conceptId, aggregateIri, conceptEditModel, model,
                graphName, !severWorkingCopyOnRename);
        ConceptNamespaceRule.requireInVocabulary(editResult.newConceptIRI, graphName);
        ConceptInputValidator.requireKnownReferences(List.of(ConceptInputView.of(conceptEditModel)), alreadyReferenced,
                graphName, VocabularyConceptLookup.of(conceptMetadataRepository, graphName));
        Optional<String> czechName = czechName(model, editResult.newConceptIRI);
        StoredLengthRule.requireConceptFits(editResult.newConceptIRI,
                czechName.orElseGet(() -> ConceptMetadataFactory.nameForMetadata(conceptEditModel.getNameModel())));

        // Reconcile NKD links and union the resulting link delta with the editor's, so a dropped link's
        // edge removal rides the same owner-keyed aggregate as the edit. The snapshot service reads
        // owner.getConceptIri(), so the metadata IRI is set to its post-edit value first. reconcileNkdLinks
        // returns its own mutable set (EditResult's are immutable copies), which we merge — re-using
        // EditResult's sets would throw. (Snapshot copies live only in PG; nothing copy-related is in the delta.)
        if (editResult.iriChanged) {
            metadata.setConceptIri(editResult.newConceptIRI);
        }
        OwnerChangeSet snapshotDelta = nkdLinkReconciler.reconcileNkdLinks(metadata, model, nkd);
        Set<Statement> toRemove = new HashSet<>(editResult.statementsToRemove);
        toRemove.addAll(snapshotDelta.toRemove);
        Set<Statement> toAdd = new HashSet<>(editResult.statementsToAdd);
        toAdd.addAll(snapshotDelta.toAdd);

        requireWritable(model, graphName, editResult.newConceptIRI, toRemove, toAdd);

        // Enqueue the merged change set (editor delta ∪ NKD copy delta), NOT a whole-graph PUT,
        // committed atomically with the metadata update below.
        outboxWriter.enqueueUpsert(graphName, aggregateIri, toRemove, toAdd);
        updateMetadataFromEditResult(metadata, conceptEditModel, editResult, severWorkingCopyOnRename);
        czechName.ifPresent(metadata::setConceptName);
        if (!editResult.newConceptIRI.equals(aggregateIri)) {
            // No updatedAt to carry over: the concept changed, so an edit staged on it is out of date.
            diagramIriMover.move(Map.of(aggregateIri, editResult.newConceptIRI), aggregateIri,
                    editResult.newConceptIRI, Map.of());
            renamedIriReferences.renamed(RenameCause.CONCEPT_RENAME, metadata.getOntologyMetadata().getId(), graphName,
                    List.of(new RenameEventWriter.Renamed(RenamedEntityType.CONCEPT, aggregateIri,
                            editResult.newConceptIRI, nameBefore, metadata.getConceptName())),
                    Set.of(graphName));
        }
        outboxRelayTrigger.nudgeAfterCommit();
        return saveAndReturnMetadata(metadata, editResult.newConceptIRI,
                contentChanged(toRemove, toAdd));
    }

    /** The concept's Czech name once edited: what its row stores as the name. */
    static Optional<String> czechName(Model model, String conceptIri) {
        return model.getResource(conceptIri).listProperties(SKOS.prefLabel, "cs").toList().stream()
                .map(label -> label.getString().trim())
                .filter(name -> !name.isEmpty())
                .sorted()
                .findFirst();
    }

    /**
     * OFN safety net (T1/T2) on the concept as it will be stored. The editor has applied its own delta to
     * {@code model}, the NKD link delta is not applied yet, so the check runs on a copy with the merged delta.
     */
    void requireWritable(Model model, String graphName, String conceptIri,
                         Set<Statement> toRemove, Set<Statement> toAdd) {
        Model written = ModelFactory.createDefaultModel().add(model);
        try {
            written.remove(List.copyOf(toRemove));
            written.add(List.copyOf(toAdd));
            ofnWriteGate.requireWritableConcepts(written, graphName, List.of(conceptIri));
        } finally {
            written.close();
        }
    }

    boolean contentChanged(Set<Statement> toRemove, Set<Statement> toAdd) {
        return !toRemove.isEmpty() || !toAdd.isEmpty();
    }

    Model fetchAndValidateGraph(String graphName) {
        Model model = jenaTDB2Repository.fetchGraph(graphName);
        if (model.isEmpty()) {
            log.error("Graph {} is empty or not found", graphName);
            throw new RdfDataMissingException("Slovník " + graphName
                    + " je evidován, ale jeho data v úložišti RDF chybí.");
        }
        return model;
    }

    void validateConceptInGraph(String conceptIRI, String graphName, Model model) {
        Resource conceptResource = model.getResource(conceptIRI);
        if (conceptResource == null || !model.containsResource(conceptResource)) {
            log.error("Concept {} not found in graph {}", conceptIRI, graphName);
            throw new RdfDataMissingException("Pojem " + conceptIRI
                    + " je evidován, ale ve slovníku " + graphName + " chybí.");
        }
    }

    ConceptEditor.EditResult performConceptEdit(Long conceptId, String conceptIri, ConceptEditModel conceptEditModel,
                                                Model model, String graphName, boolean keepIri) {
        try {
            ConceptEditor.EditResult editResult = conceptEditor.editConcept(conceptIri, conceptEditModel, model, graphName,
                    candidateIri -> isConceptIriTakenByOther(candidateIri, conceptId)
                            || graphHoldsSubject(model, candidateIri), keepIri);
            log.info("Edit completed: {} changes, IRI changed: {}, new IRI: {}",
                    editResult.changesCount, editResult.iriChanged, editResult.newConceptIRI);
            return editResult;
        } catch (ConceptValidationException | OntologyInputException e) {
            // Invalid user input stays unwrapped, so it answers 400.
            log.warn("Concept edit rejected — invalid input: {}", e.getMessage());
            throw e;
        } catch (Exception e) {
            log.error("Failed to edit concept", e);
            throw new OntologyProcessingException("Nepodařilo se upravit pojem.", e);
        }
    }

    void updateMetadataFromEditResult(ConceptMetadataEntity metadata, ConceptEditModel conceptEditModel,
                                              ConceptEditor.EditResult editResult, boolean severWorkingCopyOnRename) {
        if (editResult.iriChanged) {
            metadata.setConceptIri(editResult.newConceptIRI);

            // A working copy is tracked by shared identity with its NKD twin: its conceptIri IS the twin's
            // IRI. Relocating the IRI orphans it from the twin (deviation checks would forever report
            // CONCEPT_NOT_FOUND_IN_NKD), so a rename severs it to an ordinary draft — same rule the sync
            // path applies when a user accepts only some deviating fields.
            if (severWorkingCopyOnRename && Boolean.TRUE.equals(metadata.getIsPublished())) {
                metadata.setIsPublished(false);
                log.info("Working copy renamed to {} → severed from NKD, now a draft",
                        editResult.newConceptIRI);
            }
        }

        if (conceptEditModel.getNameModel() != null && conceptEditModel.getNameModel().getName() != null) {
            metadata.setConceptName(ConceptMetadataFactory.nameForMetadata(conceptEditModel.getNameModel()));
        }

        if (conceptEditModel.getInTezaurus() != null) {
            metadata.setInTezaurus(conceptEditModel.getInTezaurus());
        }
    }

    /**
     * Persist the metadata row at the end of an edit. When {@code contentChanged}, the concept and its
     * parent ontology are touched so {@code updatedAt} means "the concept last changed" — including
     * RDF-only changes. A no-op edit leaves both timestamps unchanged.
     */
    ConceptMetadataModel saveAndReturnMetadata(ConceptMetadataEntity metadata, String conceptIRI,
                                                       boolean contentChanged) {
        try {
            if (contentChanged) {
                // Explicit touch: an RDF-only edit dirties no mapped column, so a plain save() would be a
                // no-op and updatedAt would never move. Also propagates to the parent ontology.
                metadataTouchService.touchConceptAndOntology(metadata);
                conceptMetadataRepository.incrementRevision(metadata.getId());
            }
            ConceptMetadataEntity savedMetadata = conceptMetadataRepository.save(metadata);
            log.info("Metadata updated successfully for concept: {}", conceptIRI);
            ConceptMetadataModel result = conceptMetadataMapper.toDto(savedMetadata);
            // The loaded entity still holds the revision read before the increment.
            result.setRevision(conceptMetadataRepository.findRevisionById(metadata.getId()).orElse(null));
            return result;
        } catch (Exception e) {
            log.error("Failed to update concept metadata", e);
            throw new OntologyProcessingException("Nepodařilo se aktualizovat metadata pojmu.", e);
        }
    }

    /**
     * Tests whether an owned concept other than {@code conceptId} already claims this IRI.
     *
     * <p>Matches only owned concepts — NKD snapshot copies live in a separate table, so a
     * referenced NKD concept never counts as a collision.
     */
    /**
     * True when the graph holds triples about the IRI: a concept an upload rejected but kept because another
     * concept references it. A rename onto it would merge those triples into this concept. Referenced
     * concepts appear only as objects and NKD snapshot copies live only in PG, so neither matches.
     */
    static boolean graphHoldsSubject(Model model, String iri) {
        return model.contains(model.createResource(iri), null, (RDFNode) null);
    }

    boolean isConceptIriTakenByOther(String conceptUri, Long conceptId) {
        return conceptMetadataRepository.findByConceptIri(conceptUri)
                .filter(existing -> !existing.getId().equals(conceptId))
                .isPresent();
    }
}
