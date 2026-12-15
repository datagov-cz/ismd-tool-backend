package com.dia.ismdtoolbackend.utility.validation;

import com.dia.ismdtoolbackend.models.OntologyCreateModel;

/**
 * A create payload and the IRI made from it, both passed by {@link OntologyInputValidator}: the only input
 * {@code OntologyModelFactory} builds from. Only the validator constructs one ({@code ConceptWritePathRulesTest}).
 */
public record ValidVocabulary(String iri, OntologyCreateModel model) {
}
