package com.dia.ismdtoolbackend.utility.editor;

import com.dia.ismdtoolbackend.utility.RdfLangValues;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.DescriptionModel;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.utility.URIGenerator;
import com.dia.ismdtoolbackend.utility.UtilityMethods;
import com.dia.ismdtoolbackend.utility.validation.OntologyInputValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.SKOS;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;


@Component
@RequiredArgsConstructor
@Slf4j
public class OntologyEditor {

    public EditResult editOntology(OntologyEditModel editModel, Model model, String oldNamespace, String iri) {
        Resource existingOntology = model.getResource(iri);

        if (existingOntology == null || !model.containsResource(existingOntology)) {
            throw new IllegalArgumentException("Ontology with IRI " + iri + " not found in the model");
        }

        String newOntologyIRI = renamedIri(existingOntology,
                editModel == null || editModel.getNameModel() == null ? null : editModel.getNameModel().getName());
        // Rejects the whole edit (HTTP 400) before any model mutation.
        OntologyInputValidator.requireValid(editModel, existingOntology, newOntologyIRI);
        boolean nameChanged = !newOntologyIRI.equals(iri);
        String newNamespace = oldNamespace;

        if (nameChanged) {
            newNamespace = UtilityMethods.ensureNamespaceEndsWithDelimiter(newOntologyIRI);

            log.info("Ontology name changed, updating IRI from {} to {}", iri, newOntologyIRI);

            if (!newOntologyIRI.equals(iri)) {
                Resource targetResource = model.getResource(newOntologyIRI);
                if (model.containsResource(targetResource)) {
                    throw new OntologyValidationException(
                            "Ontology with IRI " + newOntologyIRI + " already exists in the model");
                }
            }
        }

        Set<Statement> statementsToRemove = new HashSet<>();
        Set<Statement> statementsToAdd = new HashSet<>();

        boolean supportsTransactions = model.supportsTransactions();
        if (supportsTransactions) {
            model.begin();
        }

        boolean committed = false;
        try {
            boolean iriChanged = nameChanged;
            if (iriChanged) {
                renameVocabulary(model, iri, newOntologyIRI, oldNamespace, newNamespace,
                        statementsToRemove, statementsToAdd);
            }

            if (editModel.getNameModel() != null) {
                updateName(existingOntology, editModel.getNameModel(), model, statementsToRemove, statementsToAdd,
                        newOntologyIRI);
            }

            if (editModel.getDescriptionModel() != null) {
                updateDescription(existingOntology, editModel.getDescriptionModel(), model, statementsToRemove,
                        statementsToAdd, newOntologyIRI);
            }

            model.remove(statementsToRemove.toArray(new Statement[0]));
            model.add(statementsToAdd.toArray(new Statement[0]));

            log.info("Applied {} removals and {} additions for ontology edit",
                    statementsToRemove.size(), statementsToAdd.size());

            if (supportsTransactions) {
                model.commit();
                committed = true;
            }

            boolean iriActuallyChanged = nameChanged;
            return new EditResult(newOntologyIRI, iriActuallyChanged);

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
                           Set<Statement> toRemove, Set<Statement> toAdd, String newOntologyIRI) {
        if (nameModel == null || nameModel.getName() == null) return;

        // Name is required: an empty incoming map is a no-op (merged == existing).
        Map<String, String> existing = RdfLangValues.byLanguage(existingOntology, SKOS.prefLabel);
        applyMergedLangProperty(model.getResource(newOntologyIRI), SKOS.prefLabel,
                existing, nameModel.getName(), model, toRemove, toAdd);
    }

    private void updateDescription(Resource existingOntology, DescriptionModel descModel, Model model,
                                   Set<Statement> toRemove, Set<Statement> toAdd, String newOntologyIRI) {
        if (descModel == null) return;

        Property descProperty = model.createProperty("http://purl.org/dc/terms/description");
        Resource writeOntology = model.getResource(newOntologyIRI);
        Map<String, String> existing = RdfLangValues.byLanguage(existingOntology, descProperty);
        Map<String, String> incoming = descModel.getDescription();

        // An empty/absent incoming map clears the field entirely. Removal targets the
        // write IRI so a rename+clear also cancels the stale copy renameOntologyIRI
        // staged onto the new IRI (the old-IRI live triples are removed by rename).
        if (incoming == null || incoming.isEmpty()) {
            if (!existing.isEmpty()) {
                RdfLangValues.removeAllByPredicate(writeOntology, descProperty, toRemove, toAdd);
            }
            return;
        }

        applyMergedLangProperty(writeOntology, descProperty,
                existing, incoming, model, toRemove, toAdd);
    }

    /**
     * Merges {@code incoming} ({@code lang -> value}, already read from the old IRI)
     * into {@code existing} and, if changed, removes {@code property} from
     * {@code writeResource} and rewrites the merged values onto it. Targeting the
     * write IRI for removal cancels the stale copy of this property that
     * {@code renameOntologyIRI} stages onto the new IRI on a rename; with no rename
     * the write IRI == old IRI, so it behaves as a plain remove-then-rewrite.
     */
    private void applyMergedLangProperty(Resource writeResource, Property property,
                                         Map<String, String> existing, Map<String, String> incoming,
                                         Model model, Set<Statement> toRemove, Set<Statement> toAdd) {
        Map<String, String> merged = RdfLangValues.mergeByLanguage(existing, incoming);

        if (existing.equals(merged)) return;

        RdfLangValues.removeAllByPredicate(writeResource, property, toRemove, toAdd);
        merged.forEach((language, value) ->
                toAdd.add(model.createStatement(writeResource, property, model.createLiteral(value, language))));
    }

    /**
     * Moves the vocabulary and every concept in its namespace to their new IRIs. One old-to-new
     * mapping is applied to both ends of every statement touching a moved resource, so a link
     * between two moved resources (vocabulary to concept, concept to concept) lands on both new
     * IRIs. A moved concept's {@code skos:inScheme} is set to the new vocabulary IRI even when it
     * named a stale scheme: a concept whose IRI does not prefix-match its scheme is not resolved
     * as an owned concept.
     */
    private void renameVocabulary(Model model, String oldIRI, String newIRI, String oldNamespace,
                                  String newNamespace, Set<Statement> toRemove, Set<Statement> toAdd) {
        Resource newScheme = model.getResource(newIRI);
        Map<Resource, Resource> renames = new HashMap<>(conceptRenames(model, oldNamespace, newNamespace));
        log.info("Updating {} concept IRIs from namespace '{}' to '{}'", renames.size(), oldNamespace, newNamespace);
        Set<Resource> movedConcepts = new HashSet<>(renames.keySet());
        renames.put(model.getResource(oldIRI), newScheme);

        Set<Statement> touched = new HashSet<>();
        for (Resource moved : renames.keySet()) {
            model.listStatements(moved, null, (RDFNode) null).forEachRemaining(touched::add);
            model.listStatements(null, null, moved).forEachRemaining(touched::add);
        }

        for (Statement stmt : touched) {
            Resource subject = renames.getOrDefault(stmt.getSubject(), stmt.getSubject());
            RDFNode object = stmt.getObject().isResource()
                    ? renames.getOrDefault(stmt.getObject().asResource(), stmt.getObject().asResource())
                    : stmt.getObject();
            if (movedConcepts.contains(stmt.getSubject()) && stmt.getPredicate().equals(SKOS.inScheme)) {
                object = newScheme;
            }
            toRemove.add(stmt);
            toAdd.add(model.createStatement(subject, stmt.getPredicate(), object));
        }
    }

    /**
     * The IRI of a concept after its vocabulary moves: the part below the namespace is kept. Empty for an IRI
     * outside the namespace, which does not move. The graph and the metadata rows both follow this rule.
     */
    public static Optional<String> movedIri(String iri, String oldNamespace, String newNamespace) {
        return iri.startsWith(oldNamespace)
                ? Optional.of(newNamespace + iri.substring(oldNamespace.length()))
                : Optional.empty();
    }

    private Map<Resource, Resource> conceptRenames(Model model, String oldNamespace, String newNamespace) {
        Map<Resource, Resource> renames = new HashMap<>();
        ResIterator resIter = model.listSubjects();
        while (resIter.hasNext()) {
            Resource resource = resIter.next();
            if (resource.isURIResource() && resource.hasProperty(RDF.type, SKOS.Concept)) {
                movedIri(resource.getURI(), oldNamespace, newNamespace)
                        .ifPresent(iri -> renames.put(resource, model.getResource(iri)));
            }
        }
        return renames;
    }

    /**
     * The vocabulary's IRI once {@code names} are merged into its labels: derived from the preferred name under the
     * same host when that name changes, otherwise the current IRI. Stateless, so a pre-save check gets the IRI the
     * save will.
     */
    public static String renamedIri(Resource vocabulary, Map<String, String> names) {
        String iri = vocabulary.getURI();
        String oldName = RdfLangValues.preferredName(RdfLangValues.byLanguage(vocabulary, SKOS.prefLabel));
        String newName = RdfLangValues.preferredNameAfterEdit(RdfLangValues.byLanguage(vocabulary, SKOS.prefLabel), names);
        if (newName == null || newName.isEmpty() || newName.equals(oldName)) {
            return iri;
        }
        return new URIGenerator().generateVocabularyURIFromGivenNamespace(newName,
                iri.replaceFirst("^(https?://[^/]+/).*", "$1"));
    }

    public static class EditResult {
        public final String newOntologyIRI;
        public final boolean iriChanged;

        public EditResult(String newOntologyIRI, boolean iriChanged) {
            this.newOntologyIRI = newOntologyIRI;
            this.iriChanged = iriChanged;
        }
    }
}
