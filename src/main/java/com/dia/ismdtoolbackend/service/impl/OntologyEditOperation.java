package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.exception.OntologyAlreadyExistsException;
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
import com.dia.ismdtoolbackend.repository.*;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import com.dia.ismdtoolbackend.utility.URIGenerator;
import com.dia.ismdtoolbackend.utility.UniqueViolation;
import com.dia.ismdtoolbackend.utility.UtilityMethods;
import com.dia.ismdtoolbackend.utility.validation.StoredLengthRule;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.vocabulary.RDF;
import java.util.List;
import java.util.Optional;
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

    OntologySummaryDto editOntology(Long id, OntologyEditModel ontologyEditModel) {
        if (ontologyEditModel == null) {
            throw new OntologyInputException("Data pro úpravu slovníku jsou prázdná");
        }
        OntologyMetadataEntity metadataEntity = fetchOntologyMetadata(id);
        String oldOntologyIRI = metadataEntity.getGraphName();
        initialGraphGuard.requireInitialGraphApplied(oldOntologyIRI);
        Model model = fetchOntologyModel(oldOntologyIRI);

        String oldNamespace = UtilityMethods.ensureNamespaceEndsWithDelimiter(oldOntologyIRI);
        OntologyEditor.EditResult editResult = performOntologyEdit(ontologyEditModel, model, oldNamespace, metadataEntity.getGraphName());

        log.info("Ontology edit completed: IRI changed={}", editResult.iriChanged);
        ofnWriteGate.requireWritableVocabulary(model, editResult.iriChanged ? editResult.newOntologyIRI : oldOntologyIRI);

        if (editResult.iriChanged) {
            metadataEntity = handleOntologyIRIChange(oldOntologyIRI, editResult.newOntologyIRI, model, metadataEntity);
        } else {
            saveOntologyModel(oldOntologyIRI, model);
        }

        // Both branches bump updatedAt: the IRI-change branch dirties graphName, but an edit that only
        // touches RDF (name, description) leaves every mapped column identical, so the touch is what
        // makes updatedAt move at all.
        metadataTouchService.touchOntology(metadataEntity);

        OntologySummaryDto resultModel = ontologyMetadataMapper.toSummary(metadataEntity);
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
                                                           Model model, OntologyMetadataEntity metadataEntity) {
        // The old IRI too: an upload may take it only once its graph is deleted.
        vocabularyLock.claimUntilCompletion(oldOntologyIRI, newOntologyIRI);
        initialGraphGuard.requireInitialGraphApplied(newOntologyIRI);
        requireFreeAndStorable(metadataEntity, oldOntologyIRI, newOntologyIRI);
        log.info("Starting ontology IRI change: {} -> {}", oldOntologyIRI, newOntologyIRI);

        // The rows go first: the unique graph_name settles concurrent renames, and they roll back if a later
        // step fails. A refusal here has written no graph.
        OntologyMetadataEntity updatedEntity = moveMetadata(oldOntologyIRI, newOntologyIRI, metadataEntity);

        try {
            saveOntologyModel(newOntologyIRI, model);
            log.info("Successfully saved ontology to new graph: {}", newOntologyIRI);
        } catch (Exception e) {
            log.error("Failed to save new graph to Fuseki: {}", e.getMessage());
            throw new OntologyProcessingException("Nepodařilo se uložit nový graf do Fuseki.", e);
        }

        deleteLeftGraphAfterCompletion(oldOntologyIRI, newOntologyIRI);
        return updatedEntity;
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

    private OntologyMetadataEntity moveMetadata(String oldOntologyIRI, String newOntologyIRI,
                                                OntologyMetadataEntity metadataEntity) {
        try {
            updateConceptMetadataIRIs(metadataEntity.getId(), newOntologyIRI,
                    UtilityMethods.ensureNamespaceEndsWithDelimiter(oldOntologyIRI));
            OntologyMetadataEntity updatedEntity = updateOntologyMetadata(metadataEntity, newOntologyIRI);
            ontologyMetadataRepository.flush();
            log.info("Successfully updated ontology and concept metadata in SQL");
            return updatedEntity;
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
        String oldNamespace = UtilityMethods.ensureNamespaceEndsWithDelimiter(oldOntologyIRI);
        for (ConceptMetadataEntity concept : conceptMetadataRepository.findByOntologyMetadataId(vocabulary.getId())) {
            movedConceptIri(concept, oldNamespace, newOntologyIRI)
                    .flatMap(StoredLengthRule::conceptIriProblem)
                    .ifPresent(message -> {
                        throw new OntologyValidationException("Pojem „" + concept.getConceptName() + "“: " + message);
                    });
        }
    }

    /** The concept's IRI under the new vocabulary IRI; empty when it keeps its own. */
    private static Optional<String> movedConceptIri(ConceptMetadataEntity concept, String oldNamespace,
                                                    String newOntologyIRI) {
        if (concept.getConceptIri() == null || concept.getConceptName() == null
                || !concept.getConceptIri().startsWith(oldNamespace)) {
            return Optional.empty();
        }
        URIGenerator uriGenerator = new URIGenerator();
        uriGenerator.setEffectiveNamespace(newOntologyIRI);
        return Optional.of(uriGenerator.generateConceptURI(concept.getConceptName(), null));
    }

    void updateConceptMetadataIRIs(Long ontologyMetadataId, String newGraphName,
                                           String oldNamespace) {
        List<ConceptMetadataEntity> concepts = conceptMetadataRepository.findByOntologyMetadataId(ontologyMetadataId);

        if (concepts.isEmpty()) {
            log.info("No concepts found for ontology ID {}, skipping concept metadata updates", ontologyMetadataId);
            return;
        }

        log.info("Updating {} concept metadata entries for ontology namespace change", concepts.size());

        int updatedIRICount = 0;
        int updatedGraphNameOnlyCount = 0;

        for (ConceptMetadataEntity concept : concepts) {
            String oldConceptIRI = concept.getConceptIri();
            Optional<String> newConceptIRI = movedConceptIri(concept, oldNamespace, newGraphName);

            if (newConceptIRI.isPresent()) {
                concept.setConceptIri(newConceptIRI.get());
                concept.setGraphName(newGraphName);
                log.debug("Updated concept IRI and graphName: {} -> {}", oldConceptIRI, newConceptIRI.get());
                updatedIRICount++;
            } else {
                concept.setGraphName(newGraphName);
                log.debug("Updated graphName only for concept with custom identifier: {}", oldConceptIRI);
                updatedGraphNameOnlyCount++;
            }
        }

        conceptMetadataRepository.saveAll(concepts);
        log.info("Successfully updated {} concept IRIs and {} graphNames for concepts with custom identifiers",
                 updatedIRICount, updatedGraphNameOnlyCount);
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

    OntologyMetadataEntity updateOntologyMetadata(OntologyMetadataEntity metadataEntity, String newGraphName) {
        metadataEntity.setGraphName(newGraphName);
        OntologyMetadataEntity updatedEntity = ontologyMetadataRepository.save(metadataEntity);
        log.info("Updated metadata with new graph name: {} (slug unchanged: {})", newGraphName, metadataEntity.getSlug());
        return updatedEntity;
    }
}
