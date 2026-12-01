package com.dia.ismdtoolbackend.service.impl;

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
import com.dia.ismdtoolbackend.outbox.OutboxRelayTrigger;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.utility.validation.ConceptIriNormalizer;
import com.dia.ismdtoolbackend.utility.editor.ConceptEditor;
import com.dia.ismdtoolbackend.utility.validation.StoredLengthRule;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.RDF;
import java.util.HashSet;
import java.util.List;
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
        log.info("Editing concept: ID={}, type={}",
                conceptId, conceptEditModel.getConceptType());

        ConceptIriNormalizer.normalize(conceptEditModel);

        // Take a row lock FIRST so two concurrent edits of the same concept are
        // serialized — see ConceptMetadataRepository.findWithLockById. The lock must be the first DB
        // read of the critical section (read graph → compute delta → enqueue), so it spans the whole
        // window in which a concurrent edit could enqueue an out-of-order same-aggregate outbox row.
        ConceptMetadataEntity metadata = accessGuard.fetchAndValidateMetadata(conceptId, true);
        String graphName = metadata.getGraphName();
        initialGraphGuard.requireInitialGraphApplied(graphName);

        Model model = fetchAndValidateGraph(graphName);
        validateConceptInGraph(metadata.getConceptIri(), graphName, model);

        String conceptIri = metadata.getConceptIri();

        ConceptEditor.EditResult editResult = performConceptEdit(conceptIri, conceptEditModel, model);
        if (editsName(conceptEditModel)) {
            StoredLengthRule.requireConceptFits(conceptIri, editResult.name);
        }

        // Reconcile NKD links and union the resulting link delta with the editor's, so a dropped link's
        // edge removal rides the same owner-keyed aggregate as the edit. reconcileNkdLinks
        // returns its own mutable set (EditResult's are immutable copies), which we merge — re-using
        // EditResult's sets would throw. (Snapshot copies live only in PG; nothing copy-related is in the delta.)
        OwnerChangeSet snapshotDelta = nkdLinkReconciler.reconcileNkdLinks(metadata, model, nkd);
        Set<Statement> toRemove = new HashSet<>(editResult.statementsToRemove);
        toRemove.addAll(snapshotDelta.toRemove);
        Set<Statement> toAdd = new HashSet<>(editResult.statementsToAdd);
        toAdd.addAll(snapshotDelta.toAdd);

        requireWritable(model, graphName, conceptIri, toRemove, toAdd);

        // Enqueue the merged change set (editor delta ∪ NKD copy delta), NOT a whole-graph PUT,
        // committed atomically with the metadata update below.
        outboxWriter.enqueueUpsert(graphName, conceptIri, toRemove, toAdd);
        updateMetadataFromEditResult(metadata, conceptEditModel, editResult);
        outboxRelayTrigger.nudgeAfterCommit();
        return saveAndReturnMetadata(metadata, conceptIri,
                contentChanged(toRemove, toAdd));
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

    ConceptEditor.EditResult performConceptEdit(String conceptIri, ConceptEditModel conceptEditModel, Model model) {
        try {
            ConceptEditor.EditResult editResult = conceptEditor.editConcept(conceptIri, conceptEditModel, model);
            log.info("Edit of {} completed: {} changes", conceptIri, editResult.changesCount);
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

    private static boolean editsName(ConceptEditModel edit) {
        return edit.getNameModel() != null && edit.getNameModel().getName() != null;
    }

    void updateMetadataFromEditResult(ConceptMetadataEntity metadata, ConceptEditModel conceptEditModel,
                                              ConceptEditor.EditResult editResult) {
        if (editsName(conceptEditModel)) {
            metadata.setConceptName(editResult.name);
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
            }
            ConceptMetadataEntity savedMetadata = conceptMetadataRepository.save(metadata);
            log.info("Metadata updated successfully for concept: {}", conceptIRI);
            return conceptMetadataMapper.toDto(savedMetadata);
        } catch (Exception e) {
            log.error("Failed to update concept metadata", e);
            throw new OntologyProcessingException("Nepodařilo se aktualizovat metadata pojmu.", e);
        }
    }
}
