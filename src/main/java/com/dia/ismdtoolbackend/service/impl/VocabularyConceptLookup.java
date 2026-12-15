package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.utility.validation.ConceptInputValidator.VocabularyConcepts;

import java.util.List;
import java.util.stream.Collectors;

/** The concepts a vocabulary holds, read from PG in one query; rows saved earlier in the transaction count. */
final class VocabularyConceptLookup {

    private VocabularyConceptLookup() {
    }

    static VocabularyConcepts of(ConceptMetadataRepository repository, String graphName) {
        return iris -> repository.findByConceptIriIn(List.copyOf(iris)).stream()
                .filter(concept -> graphName.equals(concept.getGraphName()))
                .map(ConceptMetadataEntity::getConceptIri)
                .collect(Collectors.toSet());
    }
}
