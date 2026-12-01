package com.dia.ismdtoolbackend.utility.editor;

import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.models.concept.*;
import com.dia.ismdtoolbackend.utility.validation.ConceptInputValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.SKOS;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

import static com.dia.ismdtoolbackend.constants.ExportConstants.Common.DEFAULT_LANG;

@Component
@RequiredArgsConstructor
@Slf4j
public class ConceptEditor {

    private final ConceptIriFactory iriFactory = new ConceptIriFactory();

    private final ConceptFieldUpdaters fieldUpdaters = new ConceptFieldUpdaters(iriFactory);

    private final Map<ConceptType, ConceptTypeEditor> typeEditors = new EnumMap<>(Map.of(
            ConceptType.TRIDA, new ClassConceptTypeEditor(fieldUpdaters),
            ConceptType.VLASTNOST, new PropertyConceptTypeEditor(fieldUpdaters),
            ConceptType.VZTAH, new RelationshipConceptTypeEditor(fieldUpdaters)));

    /**
     * Edits a concept's fields. Its IRI is permanent: no edit changes it, and {@code identifier} and
     * {@code namespace} of the edit have no effect.
     */
    public EditResult editConcept(String conceptIri, ConceptEditModel editModel, Model model) {
        Resource existingConcept = model.getResource(conceptIri);

        if (existingConcept == null || !model.containsResource(existingConcept)) {
            throw new IllegalArgumentException("Concept with IRI " + conceptIri + " not found in the model");
        }

        // Pre-flight validation: reject the whole edit (HTTP 400) before any model
        // mutation if any supplied value is invalid. Atomic — nothing is written on
        // rejection. Mirrors the validity checks the field updaters apply.
        List<ConceptInputValidator.InvalidInput> invalid = ConceptInputValidator.validate(editModel, existingConcept);
        if (!invalid.isEmpty()) {
            String detail = invalid.stream()
                    .map(ConceptInputValidator.InvalidInput::toString)
                    .collect(Collectors.joining("; "));
            throw new ConceptValidationException("Neplatné hodnoty v úpravě pojmu: " + detail);
        }

        rejectNameOfAnotherConcept(existingConcept, editModel);

        EditContext context = new EditContext(existingConcept);

        Set<Statement> statementsToRemove = new HashSet<>();
        Set<Statement> statementsToAdd = new HashSet<>();

        boolean supportsTransactions = model.supportsTransactions();
        if (supportsTransactions) {
            model.begin();
        }

        boolean committed = false;
        try {
            ConceptTypeEditor typeEditor = typeEditors.get(editModel.getConceptTypeEnum());
            if (typeEditor == null) {
                throw new IllegalArgumentException(
                        "Unsupported concept type: " + editModel.getConceptTypeEnum());
            }
            typeEditor.edit(editModel, context, model, statementsToRemove, statementsToAdd);
            dropUnchanged(statementsToRemove, statementsToAdd);
            BlankChildRestaging.apply(existingConcept, statementsToRemove, statementsToAdd);

            model.remove(statementsToRemove.toArray(new Statement[0]));
            model.add(statementsToAdd.toArray(new Statement[0]));

            log.info("Applied {} removals and {} additions", statementsToRemove.size(), statementsToAdd.size());

            if (supportsTransactions) {
                model.commit();
                committed = true;
            }

            return new EditResult(RdfLangValues.preferredName(RdfLangValues.byLanguage(existingConcept, SKOS.prefLabel)),
                    statementsToRemove, statementsToAdd);

        } catch (OntologyInputException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to edit concept: {}", conceptIri, e);
            throw new OntologyProcessingException("Failed to edit concept: " + conceptIri, e);
        } finally {
            if (supportsTransactions && !committed) {
                try {
                    model.abort();
                    log.error("Transaction aborted during concept edit");
                } catch (Exception abortException) {
                    log.error("Failed to abort transaction", abortException);
                }
            }
        }
    }

    /**
     * A new Czech name may not be one another concept of the same vocabulary has. Only a changed name is judged:
     * an uploaded vocabulary may hold equal names, and its concepts stay editable.
     */
    private static void rejectNameOfAnotherConcept(Resource concept, ConceptEditModel editModel) {
        Map<String, String> names = editModel.getNameModel() == null ? null : editModel.getNameModel().getName();
        String name = names == null || names.get(DEFAULT_LANG) == null ? "" : names.get(DEFAULT_LANG).trim();
        if (name.isEmpty() || name.equals(RdfLangValues.byLanguage(concept, SKOS.prefLabel).get(DEFAULT_LANG))) {
            return;
        }
        for (Statement scheme : concept.listProperties(SKOS.inScheme).toList()) {
            for (Resource other : concept.getModel().listSubjectsWithProperty(SKOS.inScheme, scheme.getObject()).toList()) {
                if (!other.equals(concept)
                        && name.equalsIgnoreCase(RdfLangValues.byLanguage(other, SKOS.prefLabel).get(DEFAULT_LANG))) {
                    throw new ConceptValidationException(
                            "Pojem se stejným názvem již ve slovníku existuje: „" + name + "“ (" + other.getURI() + ").");
                }
            }
        }
    }

    /** The field updaters read {@code oldConcept} and write {@code newConcept}: one and the same resource. */
    static class EditContext {
        final Resource oldConcept;
        final Resource newConcept;

        EditContext(Resource concept) {
            this.oldConcept = concept;
            this.newConcept = concept;
        }
    }

    /**
     * Every field replaces its predicate's values, so a value sent unchanged is staged as removed and added
     * again. Such a triple is no change: it leaves both sets, and an edit that changes nothing stages
     * nothing (and does not touch {@code updatedAt}). Triples with a blank node stay: a blank node has no
     * identity across edits, and {@link BlankChildRestaging} decides about those.
     */
    static void dropUnchanged(Set<Statement> toRemove, Set<Statement> toAdd) {
        Set<Statement> unchanged = new HashSet<>();
        for (Statement s : toRemove) {
            if (!s.getSubject().isAnon() && !s.getObject().isAnon() && toAdd.contains(s)) {
                unchanged.add(s);
            }
        }
        toRemove.removeAll(unchanged);
        toAdd.removeAll(unchanged);
    }

    public static class EditResult {
        /** The Czech name after the edit, or another language's when there is none. */
        public final String name;
        public final int changesCount;
        /**
         * The exact triples the edit removed and added. These are the change sets the editor
         * computes internally (see {@link ConceptEditor#editConcept}); surfaced here so the
         * outbox write path can enqueue a concept-scoped {@code DELETE/INSERT} delta instead of a
         * whole-graph replace — which is what makes concurrent edits to different concepts in one
         * graph safe under an async relay. Empty (not null) when no triples changed.
         */
        public final Set<Statement> statementsToRemove;
        public final Set<Statement> statementsToAdd;

        public EditResult(String name, Set<Statement> statementsToRemove, Set<Statement> statementsToAdd) {
            this.name = name;
            this.changesCount = statementsToRemove.size() + statementsToAdd.size();
            this.statementsToRemove = Set.copyOf(statementsToRemove);
            this.statementsToAdd = Set.copyOf(statementsToAdd);
        }
    }
}
