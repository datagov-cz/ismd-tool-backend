package com.dia.ismdtoolbackend.repository;

import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.outbox.InMemoryTdb2;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.dia.ismdtoolbackend.constants.VocabularyConstants.MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU;
import static com.dia.ismdtoolbackend.constants.VocabularyConstants.OFN_NAMESPACE_LEGAL;
import static org.assertj.core.api.Assertions.assertThat;

/** Číselník statements in concept deletes and reads, against a real in-memory dataset. */
class JenaTDB2RepositoryCodeListTest {

    private static final String GRAPH = "https://slovník.gov.cz/číselníky-test";
    private static final String OTHER_GRAPH = "https://slovník.gov.cz/jiný";
    private static final String A = GRAPH + "/pojem/a";
    private static final String B = GRAPH + "/pojem/b";
    private static final String CODE_LIST = "https://data.mvcr.gov.cz/zdroj/číselníky/sdílený";
    private static final String DATASET = "https://data.gov.cz/zdroj/datové-sady/sdílená";

    private final InMemoryTdb2 repository = new InMemoryTdb2();
    private final Model seed = ModelFactory.createDefaultModel();
    private final Property link = seed.createProperty(OfnIris.MA_INSTANCE_CISELNIKEM);
    private final Property datasetProperty =
            seed.createProperty(OFN_NAMESPACE_LEGAL + MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU);

    private Resource concept(String iri) {
        return seed.createResource(iri).addProperty(RDF.type, SKOS.Concept).addProperty(RDF.type, OWL2.Class)
                .addProperty(SKOS.prefLabel, "pojem", "cs");
    }

    private Resource codeList(Resource node) {
        return node.addProperty(RDF.type, seed.createResource(OfnIris.CISELNIK))
                .addProperty(datasetProperty, seed.createResource(DATASET));
    }

    private Model stored(String graph) {
        return repository.fetchGraph(graph);
    }

    private static boolean describes(Model model, String subject) {
        return model.contains(model.createResource(subject), null, (RDFNode) null);
    }

    @Test
    void deletingTheOnlyLinkedClassRemovesTheCodeList() {
        concept(A).addProperty(link, codeList(seed.createResource(CODE_LIST)));
        concept(B);
        repository.saveOntologyModel(GRAPH, seed);

        repository.deleteConceptsFromGraph(List.of(A), GRAPH);

        assertThat(describes(stored(GRAPH), CODE_LIST)).isFalse();
        assertThat(describes(stored(GRAPH), B)).isTrue();
    }

    @Test
    void aSharedCodeListGoesWithItsLastClass() {
        Resource shared = codeList(seed.createResource(CODE_LIST));
        concept(A).addProperty(link, shared);
        concept(B).addProperty(link, shared);
        repository.saveOntologyModel(GRAPH, seed);

        repository.deleteConceptsFromGraph(List.of(A), GRAPH);
        assertThat(stored(GRAPH).getResource(CODE_LIST).listProperties().toList()).hasSize(2);
        assertThat(stored(GRAPH).getResource(B).hasProperty(link, shared)).isTrue();

        repository.deleteConceptsFromGraph(List.of(B), GRAPH);
        assertThat(stored(GRAPH).isEmpty()).isTrue();
    }

    @Test
    void classesSharingACodeListDeletedTogetherTakeItWithThem() {
        Resource shared = codeList(seed.createResource(CODE_LIST));
        concept(A).addProperty(link, shared);
        concept(B).addProperty(link, shared);
        repository.saveOntologyModel(GRAPH, seed);

        repository.deleteConceptsFromGraph(List.of(A, B), GRAPH);

        assertThat(stored(GRAPH).isEmpty()).isTrue();
    }

    @Test
    void aCodeListThatIsAlsoAConceptKeepsItsConceptStatements() {
        concept(A).addProperty(link, codeList(concept(B)));
        repository.saveOntologyModel(GRAPH, seed);

        repository.deleteConceptsFromGraph(List.of(A), GRAPH);

        Resource survivor = stored(GRAPH).getResource(B);
        assertThat(survivor.hasProperty(RDF.type, OWL2.Class)).isTrue();
        assertThat(survivor.hasProperty(SKOS.prefLabel)).isTrue();
        assertThat(survivor.hasProperty(RDF.type, seed.createResource(OfnIris.CISELNIK))).isFalse();
        assertThat(survivor.hasProperty(datasetProperty)).isFalse();
    }

    @Test
    void aBlankCodeListIsRemoved() {
        concept(A).addProperty(link, codeList(seed.createResource()));
        repository.saveOntologyModel(GRAPH, seed);

        repository.deleteConceptsFromGraph(List.of(A), GRAPH);

        assertThat(stored(GRAPH).isEmpty()).isTrue();
    }

    @Test
    void theSameCodeListInAnotherVocabularyIsUntouched() {
        concept(A).addProperty(link, codeList(seed.createResource(CODE_LIST)));
        repository.saveOntologyModel(GRAPH, seed);
        repository.saveOntologyModel(OTHER_GRAPH, seed);

        repository.deleteConceptsFromGraph(List.of(A), GRAPH);

        assertThat(stored(OTHER_GRAPH).isIsomorphicWith(seed)).isTrue();
    }

    @Test
    void readsTheDatasetsOfThatGraphOnly() {
        codeList(seed.createResource(CODE_LIST));
        repository.saveOntologyModel(GRAPH, seed);

        assertThat(repository.fetchCodeListDatasets(CODE_LIST, GRAPH)).containsExactly(DATASET);
        assertThat(repository.fetchCodeListDatasets(CODE_LIST, OTHER_GRAPH)).isEmpty();
        assertThat(repository.fetchCodeListDatasets("urn:x> }", GRAPH)).isEmpty();
    }
}
