package com.dia.ismdtoolbackend.repository;

import com.dia.ismdtoolbackend.outbox.InMemoryTdb2;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.vocabulary.RDFS;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link JenaTDB2Repository#findReferencesFromOtherGraphs} against a real in-memory dataset. */
class JenaTDB2RepositoryFindReferencesTest {

    private static final String OWN = "https://slovník.gov.cz/doprava";
    private static final String OTHER = "https://slovník.gov.cz/logistika";
    private static final String AUTO = OWN + "/pojem/auto";

    private final InMemoryTdb2 repository = new InMemoryTdb2();

    @BeforeEach
    void setUp() {
        Model own = ModelFactory.createDefaultModel();
        own.add(own.createResource(OWN + "/pojem/kolo"), RDFS.seeAlso, own.createResource(AUTO));
        repository.saveOntologyModel(OWN, own);

        Model other = ModelFactory.createDefaultModel();
        other.add(other.createResource(OTHER + "/pojem/náklad"), RDFS.seeAlso, other.createResource(AUTO));
        other.add(other.createResource(), RDFS.seeAlso, other.createResource(AUTO));
        other.add(other.createResource(OTHER + "/pojem/jiný"), RDFS.seeAlso, other.createResource(OWN + "/pojem/x"));
        repository.saveOntologyModel(OTHER, other);
    }

    @Test
    void findsReferencesInOtherGraphsOnly() {
        assertThat(repository.findReferencesFromOtherGraphs(List.of(AUTO), Set.of(OWN), 100))
                .containsExactlyInAnyOrder(
                        new IriReference(OTHER, OTHER + "/pojem/náklad", AUTO),
                        new IriReference(OTHER, "_:blank", AUTO));
    }

    @Test
    void withNoGraphExcluded_ownReferencesCountToo() {
        assertThat(repository.findReferencesFromOtherGraphs(List.of(AUTO), Set.of(), 100))
                .extracting(IriReference::graph).contains(OWN, OTHER);
    }

    @Test
    void theLimitCapsTheRows() {
        assertThat(repository.findReferencesFromOtherGraphs(List.of(AUTO), Set.of(OWN), 1)).hasSize(1);
    }

    @Test
    void unsafeOrNoIrisFindNothing() {
        assertThat(repository.findReferencesFromOtherGraphs(List.of("bad iri"), Set.of(OWN), 100)).isEmpty();
        assertThat(repository.findReferencesFromOtherGraphs(List.of(), Set.of(OWN), 100)).isEmpty();
    }
}
