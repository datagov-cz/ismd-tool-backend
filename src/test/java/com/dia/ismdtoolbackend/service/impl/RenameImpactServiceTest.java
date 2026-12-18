package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.ConceptNotFoundException;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.exception.RdfDataMissingException;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.IriReference;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The pre-save check's refusals, and a referring graph without a vocabulary row. */
class RenameImpactServiceTest {

    private static final String GRAPH = "https://slovník.gov.cz/doprava";
    private static final String AUTO = GRAPH + "/pojem/auto";
    private static final NameModel AUTOMOBIL = Texts.name("cs", "Automobil");

    private final ConceptMetadataRepository concepts = mock(ConceptMetadataRepository.class);
    private final OntologyMetadataRepository ontologies = mock(OntologyMetadataRepository.class);
    private final JenaTDB2Repository tdb2 = mock(JenaTDB2Repository.class);
    private final RenamedIriReferences references = mock(RenamedIriReferences.class);
    private final RenameImpactService impact = new RenameImpactService(concepts, ontologies, tdb2, references);

    private void givenAuto(Model graph) {
        ConceptMetadataEntity row = new ConceptMetadataEntity();
        row.setConceptIri(AUTO);
        row.setGraphName(GRAPH);
        when(concepts.findById(1L)).thenReturn(Optional.of(row));
        when(tdb2.fetchGraph(GRAPH)).thenReturn(graph);
    }

    private static Model withAuto() {
        Model graph = ModelFactory.createDefaultModel();
        graph.createResource(AUTO).addProperty(SKOS.prefLabel, "Auto", "cs");
        return graph;
    }

    @Test
    void unknownConceptOrVocabulary_isNotFound() {
        assertThatThrownBy(() -> impact.forConcept(1L, AUTOMOBIL)).isInstanceOf(ConceptNotFoundException.class);
        assertThatThrownBy(() -> impact.forVocabulary(1L, AUTOMOBIL)).isInstanceOf(OntologyNotFoundException.class);
    }

    @Test
    void aRowWithoutRdf_isRdfDataMissing() {
        givenAuto(ModelFactory.createDefaultModel());
        OntologyMetadataEntity vocabulary = new OntologyMetadataEntity();
        vocabulary.setGraphName(GRAPH);
        when(ontologies.findById(2L)).thenReturn(Optional.of(vocabulary));
        when(tdb2.fetchMetadataProperties(GRAPH)).thenReturn(ModelFactory.createDefaultModel());

        assertThatThrownBy(() -> impact.forConcept(1L, AUTOMOBIL)).isInstanceOf(RdfDataMissingException.class);
        assertThatThrownBy(() -> impact.forVocabulary(2L, AUTOMOBIL)).isInstanceOf(RdfDataMissingException.class);
    }

    @Test
    void aFailingIsmdStore_isAnError_notAnEmptyAnswer() {
        givenAuto(withAuto());
        when(references.find(List.of(AUTO), Set.of(GRAPH)))
                .thenReturn(new RenamedIriReferences.Findings(List.of(), List.of(), "Fuseki down", true));

        assertThatThrownBy(() -> impact.forConcept(1L, AUTOMOBIL)).isInstanceOf(OntologyProcessingException.class);
    }

    @Test
    void aReferringGraphWithoutAVocabularyRow_isListedWithoutIdOrSlug() {
        givenAuto(withAuto());
        String other = "https://slovník.gov.cz/cizí";
        when(references.find(List.of(AUTO), Set.of(GRAPH))).thenReturn(new RenamedIriReferences.Findings(
                List.of(new IriReference(other, other + "/pojem/a", AUTO)), List.of(), null, true));
        when(ontologies.findAllByGraphNameIn(anyList())).thenReturn(List.of());
        when(tdb2.fetchMetadataProperties(anyList())).thenReturn(ModelFactory.createDefaultModel());

        assertThat(impact.forConcept(1L, AUTOMOBIL).ismd()).singleElement().satisfies(vocabulary -> {
            assertThat(vocabulary.ontologyId()).isNull();
            assertThat(vocabulary.slug()).isNull();
            assertThat(vocabulary.name()).isNull();
            assertThat(vocabulary.graphName()).isEqualTo(other);
            assertThat(vocabulary.references()).isEqualTo(1);
        });
    }
}
