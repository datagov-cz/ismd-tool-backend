package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.exception.EditConflictException;
import com.dia.ismdtoolbackend.exception.OntologyAlreadyExistsException;
import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.exception.RdfDataMissingException;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.controller.dto.OntologySummaryDto;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.models.*;
import com.dia.ismdtoolbackend.mapper.OntologyMetadataMapper;
import com.dia.ismdtoolbackend.ofn.OfnWriteGate;
import com.dia.ismdtoolbackend.outbox.GraphWriteLock;
import com.dia.ismdtoolbackend.rename.RenameCause;
import com.dia.ismdtoolbackend.rename.RenameEventWriter;
import com.dia.ismdtoolbackend.rename.RenamedEntityType;
import com.dia.ismdtoolbackend.repository.*;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import com.dia.ismdtoolbackend.utility.UniqueViolation;
import com.dia.ismdtoolbackend.utility.UtilityMethods;
import com.dia.ismdtoolbackend.utility.validation.StoredLengthRule;
import com.dia.ismdtoolbackend.utility.validation.UsableNameRule;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Edits a vocabulary, including the graph move and concept IRI rewrite when its IRI changes. */
@Slf4j
@Component
@RequiredArgsConstructor
class OntologyEditOperation {

    private final OntologyMetadataRepository ontologyMetadataRepository;
    private final ConceptMetadataRepository conceptMetadataRepository;
    private final JenaTDB2Repository jenaTDB2Repository;
    private final OntologyEditor ontologyEditor;
    private final MetadataTouchService metadataTouchService;
    private final OntologyMetadataMapper ontologyMetadataMapper;
    private final OntologyMetadataEnricher metadataEnricher;
    private final InitialGraphGuard initialGraphGuard;
    private final OfnWriteGate ofnWriteGate;
    private final VocabularyLock vocabularyLock;
    private final GraphWriteLock graphWriteLock;
    private final VocabularyRenameRows renameRows;
    private final RenamedIriReferences renamedIriReferences;

    OntologySummaryDto editOntology(Long id, OntologyEditModel ontologyEditModel) {
        if (ontologyEditModel == null) {
            throw new OntologyInputException("Data pro úpravu slovníku jsou prázdná");
        }
        UsableNameRule.requireVocabularyName(ontologyEditModel.getNameModel());
        OntologyMetadataEntity metadataEntity = fetchOntologyMetadata(id);
        String oldOntologyIRI = metadataEntity.getGraphName();
        // The whole graph is read and replaced: no concept write may run, or wait to be applied, meanwhile.
        graphWriteLock.claimUntilCompletion(oldOntologyIRI);
        requireStillAt(id, oldOntologyIRI);
        // Under the graph claim: a concurrent edit of this vocabulary has committed or not started.
        EditConflictException.requireRevision(ontologyEditModel.getExpectedRevision(),
                () -> ontologyMetadataRepository.findRevisionById(id),
                "Slovník mezitím uložil někdo jiný (nebo jiná karta). Načtěte jej znovu a změny proveďte znovu.");
        initialGraphGuard.requireNoUnappliedWrites(oldOntologyIRI);
        Model model = fetchOntologyModel(oldOntologyIRI);

        String oldNamespace = UtilityMethods.ensureNamespaceEndsWithDelimiter(oldOntologyIRI);
        String nameBefore = ConceptEditOperation.czechName(model, oldOntologyIRI).orElse(null);
        OntologyEditor.EditResult editResult = performOntologyEdit(ontologyEditModel, model, oldNamespace, metadataEntity.getGraphName());

        log.info("Ontology edit completed: IRI changed={}", editResult.iriChanged);
        ofnWriteGate.requireWritableVocabulary(model, editResult.iriChanged ? editResult.newOntologyIRI : oldOntologyIRI);

        if (editResult.iriChanged) {
            metadataEntity = handleOntologyIRIChange(oldOntologyIRI, editResult.newOntologyIRI, model, metadataEntity,
                    nameBefore, ConceptEditOperation.czechName(model, editResult.newOntologyIRI).orElse(null));
        } else {
            saveOntologyModel(oldOntologyIRI, model);
        }

        // Both branches bump updatedAt: the IRI-change branch dirties graphName, but an edit that only
        // touches RDF (name, description) leaves every mapped column identical, so the touch is what
        // makes updatedAt move at all.
        metadataTouchService.touchOntology(metadataEntity);
        // Only the vocabulary's own edit moves its revision; concept writes move just updatedAt.
        ontologyMetadataRepository.incrementRevision(metadataEntity.getId());

        OntologySummaryDto resultModel = ontologyMetadataMapper.toSummary(metadataEntity);
        resultModel.setRevision(ontologyMetadataRepository.findRevisionById(metadataEntity.getId()).orElse(null));
        metadataEnricher.enrichMetadataFromRDF(resultModel, metadataEntity);
        resultModel.setConceptCount((int) conceptMetadataRepository.countByGraphName(metadataEntity.getGraphName()));
        return resultModel;
    }

    OntologyMetadataEntity fetchOntologyMetadata(Long id) {
        Optional<OntologyMetadataEntity> ontologyMetadataOpt = ontologyMetadataRepository.findById(id);
        if (ontologyMetadataOpt.isEmpty()) {
            log.error("Ontology with ID {} not found", id);
            throw new OntologyNotFoundException("Slovník s ID " + id + " nebyl nalezen.");
        }
        return ontologyMetadataOpt.get();
    }

    /** The row was read before the claim: a rename may have committed in between. */
    private void requireStillAt(Long id, String graphName) {
        if (!ontologyMetadataRepository.existsByIdAndGraphName(id, graphName)) {
            throw new OntologyCreationConflictException(
                    "Slovník byl mezitím přejmenován nebo smazán, načtěte jej znovu: " + graphName);
        }
    }

    Model fetchOntologyModel(String ontologyIRI) {
        Model model = jenaTDB2Repository.fetchGraph(ontologyIRI);
        if (model.isEmpty()) {
            log.error("Ontology model is empty for IRI: {}", ontologyIRI);
            throw new RdfDataMissingException("Slovník " + ontologyIRI
                    + " je evidován, ale jeho data v úložišti RDF chybí.");
        }
        return model;
    }

    OntologyEditor.EditResult performOntologyEdit(OntologyEditModel editModel, Model model, String oldNamespace, String iri) {
        return ontologyEditor.editOntology(editModel, model, oldNamespace, iri);
    }

    OntologyMetadataEntity handleOntologyIRIChange(String oldOntologyIRI, String newOntologyIRI,
                                                   Model model, OntologyMetadataEntity metadataEntity,
                                                   String oldName, String newName) {
        // The old IRI too: an upload may take it only once its graph is deleted.
        vocabularyLock.claimUntilCompletion(oldOntologyIRI, newOntologyIRI);
        // A queued delete of an earlier vocabulary with the new IRI would remove the moved graph.
        initialGraphGuard.requireNoUnappliedWrites(newOntologyIRI);
        requireFreeAndStorable(metadataEntity, oldOntologyIRI, newOntologyIRI);
        log.info("Starting ontology IRI change: {} -> {}", oldOntologyIRI, newOntologyIRI);
        List<RenameEventWriter.Renamed> moved = movedIris(metadataEntity, oldOntologyIRI, newOntologyIRI,
                oldName, newName);

        // The rows go first: the unique graph_name settles concurrent renames, and they roll back if a later
        // step fails. A refusal here has written no graph.
        OntologyMetadataEntity updatedEntity = moveMetadata(newOntologyIRI, metadataEntity);

        try {
            saveOntologyModel(newOntologyIRI, model);
            log.info("Successfully saved ontology to new graph: {}", newOntologyIRI);
        } catch (Exception e) {
            log.error("Failed to save new graph to Fuseki: {}", e.getMessage());
            throw new OntologyProcessingException("Nepodařilo se uložit nový graf do Fuseki.", e);
        }

        deleteLeftGraphAfterCompletion(oldOntologyIRI, newOntologyIRI);
        renamedIriReferences.renamed(RenameCause.VOCABULARY_RENAME, updatedEntity.getId(), newOntologyIRI, moved,
                Set.of(oldOntologyIRI, newOntologyIRI));
        return updatedEntity;
    }

    /** The vocabulary's IRI and its concepts' IRIs, old to new; a moved concept keeps its name. */
    private List<RenameEventWriter.Renamed> movedIris(OntologyMetadataEntity vocabulary, String oldOntologyIRI,
                                                      String newOntologyIRI, String oldName, String newName) {
        List<RenameEventWriter.Renamed> moved = new ArrayList<>();
        moved.add(new RenameEventWriter.Renamed(RenamedEntityType.VOCABULARY, oldOntologyIRI, newOntologyIRI,
                oldName, newName));
        for (ConceptMetadataEntity concept : conceptMetadataRepository.findByOntologyMetadataId(vocabulary.getId())) {
            VocabularyRenameRows.movedIri(concept, oldOntologyIRI, newOntologyIRI)
                    .ifPresent(iri -> moved.add(new RenameEventWriter.Renamed(RenamedEntityType.CONCEPT,
                            concept.getConceptIri(), iri, concept.getConceptName(), concept.getConceptName())));
        }
        return moved;
    }

    /** The graph the rows end up not pointing at: the old one after a commit, the new one after a rollback. */
    private void deleteLeftGraphAfterCompletion(String oldOntologyIRI, String newOntologyIRI) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            /** Ahead of the claims' release. */
            @Override
            public int getOrder() {
                return 0;
            }

            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    deleteLeftGraph(oldOntologyIRI);
                } else if (status == STATUS_ROLLED_BACK) {
                    deleteLeftGraph(newOntologyIRI);
                } else {
                    log.error("Rename {} -> {} ended in an unknown state; both graphs are kept", oldOntologyIRI,
                            newOntologyIRI);
                }
            }
        });
    }

    private void deleteLeftGraph(String graphName) {
        try {
            deleteOntologyGraph(graphName);
            log.info("Deleted graph {} left by a vocabulary rename", graphName);
        } catch (Exception e) {
            log.warn("Failed to delete graph {} left by a vocabulary rename. Manual cleanup may be needed: {}",
                    graphName, e.getMessage());
        }
    }

    private OntologyMetadataEntity moveMetadata(String newOntologyIRI, OntologyMetadataEntity metadataEntity) {
        try {
            return renameRows.move(metadataEntity, newOntologyIRI);
        } catch (OntologyCreationConflictException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof DataIntegrityViolationException refused && UniqueViolation.is(refused)) {
                log.info("Rejecting ontology rename, IRI {} or one of its concept IRIs is taken", newOntologyIRI);
                throw new OntologyAlreadyExistsException("Slovník nebo pojem se stejným IRI již existuje ("
                        + newOntologyIRI + "). Zvolte jiný název.");
            }
            log.error("Failed to update SQL for ontology IRI change to {}", newOntologyIRI, e);
            throw new OntologyProcessingException("Nepodařilo se aktualizovat databázi.", e);
        }
    }

    /**
     * Refuses, before any store is written, a new IRI that another vocabulary holds (saving its graph would
     * replace that vocabulary's data) or one that makes an IRI too long to store.
     */
    private void requireFreeAndStorable(OntologyMetadataEntity vocabulary, String oldOntologyIRI,
                                        String newOntologyIRI) {
        if (ontologyMetadataRepository.findByGraphName(newOntologyIRI).isPresent()) {
            throw new OntologyAlreadyExistsException(
                    "Slovník se stejným názvem (IRI " + newOntologyIRI + ") již existuje. Zvolte jiný název.");
        }
        StoredLengthRule.requireVocabularyFits(newOntologyIRI);
        for (ConceptMetadataEntity concept : conceptMetadataRepository.findByOntologyMetadataId(vocabulary.getId())) {
            VocabularyRenameRows.movedIri(concept, oldOntologyIRI, newOntologyIRI)
                    .flatMap(StoredLengthRule::conceptIriProblem)
                    .ifPresent(message -> {
                        throw new OntologyValidationException("Pojem „" + concept.getConceptName() + "“: " + message);
                    });
        }
    }

    void saveOntologyModel(String ontologyIRI, Model model) {
        try {
            jenaTDB2Repository.saveOntologyModel(ontologyIRI, model);
            log.info("Saved/updated ontology model for graph: {}", ontologyIRI);
        } catch (Exception e) {
            log.error("Failed to save ontology model: {}", e.getMessage());
            throw new OntologyProcessingException("Nepodařilo se uložit změny slovníku.", e);
        }
    }

    void deleteOntologyGraph(String ontologyIRI) {
        jenaTDB2Repository.deleteGraph(ontologyIRI);
    }
}
