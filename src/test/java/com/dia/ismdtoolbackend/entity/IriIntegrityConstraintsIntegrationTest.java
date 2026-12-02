package com.dia.ismdtoolbackend.entity;

import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.testsupport.pg.PgTestData;
import com.dia.ismdtoolbackend.testsupport.pg.PlainJpaIT;
import com.dia.ismdtoolbackend.testsupport.pg.PostgresIntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Changelog 030 on real Postgres: every concept row lies in its vocabulary's graph, under its IRI, and a
 * vocabulary with concepts keeps its graph. Writes go through plain SQL, so only the database judges them.
 */
@PlainJpaIT
class IriIntegrityConstraintsIntegrationTest extends PostgresIntegrationTestBase {

    private static final String GRAPH = "https://slovník.gov.cz/doprava";
    private static final String OTHER_GRAPH = "https://slovník.gov.cz/zdravotnictví";

    @Autowired private PgTestData data;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void constraintsExist() {
        assertThat(jdbc.queryForList("""
                SELECT conname FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace
                WHERE n.nspname = 'ismd_schema'
                  AND conname IN ('uq_ontologies_id_graph_name', 'fk_concepts_ontology_graph', 'ck_concepts_iri_in_graph')
                """, String.class))
                .containsExactlyInAnyOrder("uq_ontologies_id_graph_name", "fk_concepts_ontology_graph",
                        "ck_concepts_iri_in_graph");
    }

    @Test
    void conceptUnderItsGraphIsStored() {
        long vocabulary = data.createOntology("doprava", GRAPH).getId();

        assertThatCode(() -> insertConcept(vocabulary, GRAPH + "/pojem/vozidlo", GRAPH)).doesNotThrowAnyException();
    }

    @Test
    void conceptOutsideItsGraphIsRefused() {
        long vocabulary = data.createOntology("doprava", GRAPH).getId();

        assertThatThrownBy(() -> insertConcept(vocabulary, OTHER_GRAPH + "/pojem/vozidlo", GRAPH))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_concepts_iri_in_graph");
    }

    @Test
    void graphIsMatchedUpToTheSlash() {
        long vocabulary = data.createOntology("doprava", GRAPH).getId();

        assertThatThrownBy(() -> insertConcept(vocabulary, GRAPH + "-2/pojem/vozidlo", GRAPH))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_concepts_iri_in_graph");
    }

    @Test
    void conceptInAnotherVocabularysGraphIsRefused() {
        long vocabulary = data.createOntology("doprava", GRAPH).getId();
        data.createOntology("zdravotnictvi", OTHER_GRAPH);

        assertThatThrownBy(() -> insertConcept(vocabulary, OTHER_GRAPH + "/pojem/vozidlo", OTHER_GRAPH))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_concepts_ontology_graph");
    }

    @Test
    void vocabularyWithConceptsKeepsItsGraph() {
        var vocabulary = data.createOntology("doprava", GRAPH);
        data.createConcept(vocabulary, GRAPH + "/pojem/vozidlo", "Vozidlo", ConceptType.TRIDA);

        assertThatThrownBy(() -> jdbc.update("UPDATE ismd_schema.ontologies SET graph_name = ? WHERE id = ?",
                OTHER_GRAPH, vocabulary.getId()))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_concepts_ontology_graph");
    }

    @Test
    void conceptIriIsRequired() {
        long vocabulary = data.createOntology("doprava", GRAPH).getId();

        assertThatThrownBy(() -> insertConcept(vocabulary, null, GRAPH))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("concept_iri");
    }

    @Test
    void conceptGraphIsRequired() {
        long vocabulary = data.createOntology("doprava", GRAPH).getId();

        assertThatThrownBy(() -> insertConcept(vocabulary, GRAPH + "/pojem/vozidlo", null))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("graph_name");
    }

    @Test
    void vocabularyGraphIsRequired() {
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO ismd_schema.ontologies (slug, graph_name, created_at) VALUES ('doprava', NULL, now())"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("graph_name");
    }

    private void insertConcept(long vocabulary, String iri, String graph) {
        jdbc.update("""
                INSERT INTO ismd_schema.concepts (slug, concept_iri, graph_name, ontology_metadata_id, created_at)
                VALUES ('vozidlo', ?, ?, ?, now())
                """, iri, graph, vocabulary);
    }
}
