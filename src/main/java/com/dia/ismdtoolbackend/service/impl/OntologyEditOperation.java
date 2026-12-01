package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.outbox.GraphWriteLock;
import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.exception.RdfDataMissingException;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.controller.dto.OntologySummaryDto;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.models.*;
import com.dia.ismdtoolbackend.mapper.OntologyMetadataMapper;
import com.dia.ismdtoolbackend.ofn.OfnWriteGate;
import com.dia.ismdtoolbackend.repository.*;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.vocabulary.RDF;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Edits a vocabulary's labels; its IRI, graph and slug never change. */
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
    private final GraphWriteLock graphWriteLock;

    OntologySummaryDto editOntology(Long id, OntologyEditModel ontologyEditModel) {
        if (ontologyEditModel == null) {
            throw new OntologyInputException("Data pro úpravu slovníku jsou prázdná");
        }
        OntologyMetadataEntity metadataEntity = fetchOntologyMetadata(id);
        String ontologyIRI = metadataEntity.getGraphName();
        // The whole graph is read and replaced: no concept write may run, or wait to be applied, meanwhile.
        graphWriteLock.claimUntilCompletion(ontologyIRI);
        initialGraphGuard.requireNoUnappliedWrites(ontologyIRI);
        Model model = fetchOntologyModel(ontologyIRI);

        ontologyEditor.editOntology(ontologyEditModel, model, ontologyIRI);
        ofnWriteGate.requireWritableVocabulary(model, ontologyIRI);
        saveOntologyModel(ontologyIRI, model);

        // An edit only touches RDF and leaves every mapped column as it was, so the touch is what moves updatedAt.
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

    void saveOntologyModel(String ontologyIRI, Model model) {
        try {
            jenaTDB2Repository.saveOntologyModel(ontologyIRI, model);
            log.info("Saved/updated ontology model for graph: {}", ontologyIRI);
        } catch (Exception e) {
            log.error("Failed to save ontology model: {}", e.getMessage());
            throw new OntologyProcessingException("Nepodařilo se uložit změny slovníku.", e);
        }
    }
}
