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
import java.util.function.Predicate;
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
     * Edits a concept without a uniqueness check on renames.
     */
    public EditResult editConcept(String conceptIri, ConceptEditModel editModel, Model model, String graphName) {
        return editConcept(conceptIri, editModel, model, graphName, iri -> false);
    }

    /**
     * Edits a concept, renaming it when the supplied name derives a new IRI (from the name only).
     *
     * @param iriTaken tests whether a candidate IRI is taken: claimed by another owned concept, or holding
     *                 stored triples without a concept row; a rename onto a taken IRI is rejected with HTTP 400
     */
    public EditResult editConcept(String conceptIri, ConceptEditModel editModel, Model model, String graphName,
                                  Predicate<String> iriTaken) {
        return editConcept(conceptIri, editModel, model, graphName, iriTaken, false);
    }

    /** As above; with {@code keepIri} a name change only changes the labels. */
    public EditResult editConcept(String conceptIri, ConceptEditModel editModel, Model model, String graphName,
                                  Predicate<String> iriTaken, boolean keepIri) {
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

        iriFactory.useEffectiveNamespace(graphName);

        String newConceptIRI = keepIri ? conceptIri
                : renamedIri(existingConcept, graphName,
                        editModel.getNameModel() == null ? null : editModel.getNameModel().getName());
        boolean nameChanged = !newConceptIRI.equals(conceptIri);
        if (nameChanged) {
            log.info("Name changed, updating IRI from {} to {}", conceptIri, newConceptIRI);

            // The caller decides what counts as taken (see the iriTaken parameter).
            if (iriTaken.test(newConceptIRI)) {
                throw new ConceptValidationException(
                        "Pojem se stejným názvem již v ontologii existuje: " + newConceptIRI);
            }
        }

        EditContext context = new EditContext(model, conceptIri, newConceptIRI);

        Set<Statement> statementsToRemove = new HashSet<>();
        Set<Statement> statementsToAdd = new HashSet<>();

        boolean supportsTransactions = model.supportsTransactions();
        if (supportsTransactions) {
            model.begin();
        }

        boolean committed = false;
        try {
            if (nameChanged) {
                renameConceptIRI(model, conceptIri, newConceptIRI, statementsToRemove, statementsToAdd);
            }

            ConceptTypeEditor typeEditor = typeEditors.get(editModel.getConceptTypeEnum());
            if (typeEditor == null) {
                throw new IllegalArgumentException(
                        "Unsupported concept type: " + editModel.getConceptTypeEnum());
            }
            typeEditor.edit(editModel, context, model, statementsToRemove, statementsToAdd);
            dropUnchanged(statementsToRemove, statementsToAdd);
            BlankChildRestaging.apply(context.oldConcept, context.newConcept, statementsToRemove, statementsToAdd);

            model.remove(statementsToRemove.toArray(new Statement[0]));
            model.add(statementsToAdd.toArray(new Statement[0]));

            log.info("Applied {} removals and {} additions", statementsToRemove.size(), statementsToAdd.size());

            if (supportsTransactions) {
                model.commit();
                committed = true;
            }

            return new EditResult(newConceptIRI, nameChanged, statementsToRemove, statementsToAdd);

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
     * Relocates every triple touching {@code oldIRI} onto {@code newIRI},
     * copying ALL predicates unconditionally. The field updaters run afterwards
     * against {@code newConcept}; because the data is now present under the new
     * IRI, their remove-by-predicate + write-if-changed logic mutates only the
     * fields the edit actually changes, and leaves unchanged characteristics in
     * place. Copying everything (rather than excluding edited predicates) is what
     * prevents an unchanged field from being deleted-but-never-rewritten.
     */
    private void renameConceptIRI(Model model, String oldIRI, String newIRI,
                                   Set<Statement> toRemove, Set<Statement> toAdd) {
        Resource oldConcept = model.getResource(oldIRI);
        Resource newConcept = model.getResource(newIRI);

        StmtIterator iter = model.listStatements(oldConcept, null, (RDFNode) null);
        while (iter.hasNext()) {
            Statement stmt = iter.next();
            toRemove.add(stmt);
            toAdd.add(model.createStatement(newConcept, stmt.getPredicate(), stmt.getObject()));
        }

        iter = model.listStatements(null, null, oldConcept);
        while (iter.hasNext()) {
            Statement stmt = iter.next();
            toRemove.add(stmt);
            toAdd.add(model.createStatement(stmt.getSubject(), stmt.getPredicate(), newConcept));
        }
    }

    /**
     * The concept's IRI once {@code names} are merged into its labels: derived from the preferred name when that name
     * changes, otherwise the current IRI. The edit's identifier plays no part. Stateless, so a pre-save check gets
     * the IRI the save will.
     */
    public static String renamedIri(Resource concept, String graphName, Map<String, String> names) {
        String oldName = RdfLangValues.preferredName(RdfLangValues.byLanguage(concept, SKOS.prefLabel));
        String newName = RdfLangValues.preferredNameAfterEdit(RdfLangValues.byLanguage(concept, SKOS.prefLabel), names);
        if (newName == null || newName.isEmpty() || newName.equals(oldName)) {
            return concept.getURI();
        }
        ConceptIriFactory factory = new ConceptIriFactory();
        factory.useEffectiveNamespace(graphName);
        return factory.generateConceptURI(newName, null);
    }

    static class EditContext {
        final Resource oldConcept;
        final Resource newConcept;
        final Model model;

        public EditContext(Model model, String oldIRI, String newIRI) {
            this.model = model;
            this.oldConcept = model.getResource(oldIRI);
            this.newConcept = model.getResource(newIRI);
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
        public final String newConceptIRI;
        public final boolean iriChanged;
        public final int changesCount;
        /**
         * The exact triples the edit removed and added. These are the change sets the editor
         * computes internally (see {@link ConceptEditor#editConcept}); surfaced here so the
         * outbox write path can enqueue a concept-scoped {@code DELETE/INSERT} delta instead of a
         * whole-graph replace — which is what makes concurrent edits to different concepts in one
         * graph safe under an async relay. For a rename, {@code statementsToRemove} covers the old
         * IRI's outgoing AND incoming edges and {@code statementsToAdd} their relocations onto the
         * new IRI. Empty (not null) when no triples changed.
         */
        public final Set<Statement> statementsToRemove;
        public final Set<Statement> statementsToAdd;

        /**
         * Back-compat constructor (no change sets) — used by tests that build an {@code EditResult}
         * directly. Real edits go through {@link #EditResult(String, boolean, Set, Set)}.
         */
        public EditResult(String newConceptIRI, boolean iriChanged, int changesCount) {
            this(newConceptIRI, iriChanged, changesCount, Set.of(), Set.of());
        }

        public EditResult(String newConceptIRI, boolean iriChanged,
                          Set<Statement> statementsToRemove, Set<Statement> statementsToAdd) {
            this(newConceptIRI, iriChanged,
                    statementsToRemove.size() + statementsToAdd.size(),
                    statementsToRemove, statementsToAdd);
        }

        private EditResult(String newConceptIRI, boolean iriChanged, int changesCount,
                           Set<Statement> statementsToRemove, Set<Statement> statementsToAdd) {
            this.newConceptIRI = newConceptIRI;
            this.iriChanged = iriChanged;
            this.changesCount = changesCount;
            this.statementsToRemove = Set.copyOf(statementsToRemove);
            this.statementsToAdd = Set.copyOf(statementsToAdd);
        }
    }
}
