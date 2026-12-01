package com.dia.ismdtoolbackend.utility.validation;

import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;

import java.util.Optional;

/**
 * Names and IRIs must fit their metadata columns. The slug needs no rule of its own: it is built from parts
 * of the IRI and is shorter. Lengths count code points, as Postgres counts characters.
 */
public final class StoredLengthRule {

    /** Width of {@code concept_name}, {@code concept_iri}, {@code graph_name} and {@code slug}. */
    public static final int MAX_LENGTH = 255;

    private StoredLengthRule() {
    }

    /** Why the concept IRI cannot be stored; empty when it fits. */
    public static Optional<String> conceptIriProblem(String conceptIri) {
        return problem("IRI pojmu je příliš dlouhé", conceptIri, "Zkraťte název pojmu nebo slovníku.");
    }

    /**
     * @param name the stored name, null when it is not being set
     * @throws ConceptValidationException when the concept's IRI or name is too long
     */
    public static void requireConceptFits(String conceptIri, String name) {
        problem("Název pojmu je příliš dlouhý", name, "Zkraťte název pojmu.")
                .or(() -> conceptIriProblem(conceptIri))
                .ifPresent(message -> {
                    throw new ConceptValidationException(message);
                });
    }

    /** @throws OntologyValidationException when the vocabulary IRI is too long */
    public static void requireVocabularyFits(String vocabularyIri) {
        problem("IRI slovníku je příliš dlouhé", vocabularyIri, "Zkraťte název slovníku.")
                .ifPresent(message -> {
                    throw new OntologyValidationException(message);
                });
    }

    private static Optional<String> problem(String what, String value, String advice) {
        int length = value == null ? 0 : value.codePointCount(0, value.length());
        return length <= MAX_LENGTH ? Optional.empty()
                : Optional.of(what + " (" + length + " znaků, nejvýše " + MAX_LENGTH + "). " + advice);
    }
}
