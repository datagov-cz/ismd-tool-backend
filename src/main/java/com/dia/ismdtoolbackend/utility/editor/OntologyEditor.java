package com.dia.ismdtoolbackend.utility.editor;

import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.models.DescriptionModel;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.SKOS;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.dia.ismdtoolbackend.constants.ExportConstants.Common.DEFAULT_LANG;

@Component
@RequiredArgsConstructor
@Slf4j
public class OntologyEditor {

    /** Edits a vocabulary's labels in {@code model}. Its IRI is permanent: no edit changes it. */
    public void editOntology(OntologyEditModel editModel, Model model, String iri) {
        Resource existingOntology = model.getResource(iri);

        if (existingOntology == null || !model.containsResource(existingOntology)) {
            throw new IllegalArgumentException("Ontology with IRI " + iri + " not found in the model");
        }

        Set<Statement> statementsToRemove = new HashSet<>();
        Set<Statement> statementsToAdd = new HashSet<>();

        boolean supportsTransactions = model.supportsTransactions();
        if (supportsTransactions) {
            model.begin();
        }

        boolean committed = false;
        try {
            if (editModel.getNameModel() != null) {
                updateName(existingOntology, editModel.getNameModel(), model, statementsToRemove, statementsToAdd);
            }

            if (editModel.getDescriptionModel() != null) {
                updateDescription(existingOntology, editModel.getDescriptionModel(), model, statementsToRemove,
                        statementsToAdd);
            }

            model.remove(statementsToRemove.toArray(new Statement[0]));
            model.add(statementsToAdd.toArray(new Statement[0]));

            log.info("Applied {} removals and {} additions for ontology edit",
                    statementsToRemove.size(), statementsToAdd.size());

            if (supportsTransactions) {
                model.commit();
                committed = true;
            }

        } catch (Exception e) {
            log.error("Failed to edit ontology: {}", iri, e);
            throw new OntologyProcessingException("Failed to edit ontology: " + iri, e);
        } finally {
            if (supportsTransactions && !committed) {
                try {
                    model.abort();
                    log.error("Transaction aborted during ontology edit");
                } catch (Exception abortException) {
                    log.error("Failed to abort transaction", abortException);
                }
            }
        }
    }

    private void updateName(Resource existingOntology, NameModel nameModel, Model model,
                           Set<Statement> toRemove, Set<Statement> toAdd) {
        if (nameModel == null || nameModel.getName() == null) return;

        // Name is required: an empty incoming map is a no-op (merged == existing).
        Map<String, String> existing = RdfLangValues.byLanguage(existingOntology, SKOS.prefLabel);
        applyMergedLangProperty(existingOntology, SKOS.prefLabel,
                existing, nameModel.getName(), model, toRemove, toAdd);
    }

    private void updateDescription(Resource existingOntology, DescriptionModel descModel, Model model,
                                   Set<Statement> toRemove, Set<Statement> toAdd) {
        if (descModel == null) return;

        Property descProperty = model.createProperty("http://purl.org/dc/terms/description");
        Map<String, String> existing = RdfLangValues.byLanguage(existingOntology, descProperty);
        Map<String, String> incoming = descModel.getDescription();

        // An empty/absent incoming map clears the field entirely.
        if (incoming == null || incoming.isEmpty()) {
            if (!existing.isEmpty()) {
                RdfLangValues.removeAllByPredicate(existingOntology, descProperty, toRemove, toAdd);
            }
            return;
        }

        applyMergedLangProperty(existingOntology, descProperty,
                existing, incoming, model, toRemove, toAdd);
    }

    /** Merges {@code incoming} into {@code existing} and, if changed, rewrites {@code property} of {@code ontology}. */
    private void applyMergedLangProperty(Resource ontology, Property property,
                                         Map<String, String> existing, Map<String, String> incoming,
                                         Model model, Set<Statement> toRemove, Set<Statement> toAdd) {
        Map<String, String> merged = new HashMap<>(existing);
        for (Map.Entry<String, String> entry : incoming.entrySet()) {
            if (entry.getValue() == null || entry.getValue().trim().isEmpty()) {
                merged.remove(entry.getKey());
            } else {
                merged.put(entry.getKey(), entry.getValue().trim());
            }
        }

        if (existing.equals(merged)) return;

        RdfLangValues.removeAllByPredicate(ontology, property, toRemove, toAdd);
        for (Map.Entry<String, String> entry : merged.entrySet()) {
            String languageTag = entry.getKey() != null && !entry.getKey().trim().isEmpty()
                    ? entry.getKey()
                    : DEFAULT_LANG;
            toAdd.add(model.createStatement(ontology, property,
                    model.createLiteral(entry.getValue(), languageTag)));
        }
    }
}
