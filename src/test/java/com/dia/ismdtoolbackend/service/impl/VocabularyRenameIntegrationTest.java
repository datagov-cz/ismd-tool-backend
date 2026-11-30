package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.exception.OntologyAlreadyExistsException;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowIT;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowTestBase;
import org.apache.jena.rdf.model.Model;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Saving a graph replaces it, so a rename must never reach a graph another vocabulary holds. */
@OutboxFlowIT
@Import(NkdWritePathsIntegrationTest.Beans.class)
class VocabularyRenameIntegrationTest extends OutboxFlowTestBase {

    private static final String USER = "user123";

    @MockitoBean private NkdSparqlClient nkdSparqlClient;
    @Autowired @Qualifier("nkdOntologyService") private OntologyServiceImpl ontologyService;
    @Autowired private OntologyMetadataRepository ontologies;
    @Autowired private JdbcTemplate jdbc;

    private Long id;
    private String graph;
    private Long otherId;
    private String otherGraph;

    @BeforeEach
    void setUp() {
        var created = ontologyService.createOntology(vocabulary("První"), USER);
        id = created.getId();
        graph = created.getGraphName();
        var other = ontologyService.createOntology(vocabulary("Druhý"), "another-user");
        otherId = other.getId();
        otherGraph = other.getGraphName();
    }

    private static NameModel name(String cs) {
        NameModel model = new NameModel();
        model.setName(Map.of("cs", cs));
        return model;
    }

    private static OntologyCreateModel vocabulary(String cs) {
        OntologyCreateModel model = new OntologyCreateModel();
        model.setNamespace("https://example.org/");
        model.setNameModel(name(cs));
        return model;
    }

    private static OntologyEditModel rename(String cs) {
        OntologyEditModel edit = new OntologyEditModel();
        edit.setNameModel(name(cs));
        return edit;
    }

    @Test
    void ontoAnotherVocabularyLeavesBothAlone() {
        Model before = tdb2.fetchGraph(otherGraph);

        assertThatThrownBy(() -> ontologyService.editOntology(id, rename("Druhý")))
                .isInstanceOf(OntologyAlreadyExistsException.class);

        assertThat(tdb2.fetchGraph(otherGraph).isIsomorphicWith(before)).isTrue();
        assertThat(tdb2.fetchGraph(graph).isEmpty()).isFalse();
    }

    /** Both pass the check; the second waits on the first's row and loses, before writing any graph. */
    @Test
    void concurrentRenamesToOneNameHaveOneWinner() throws Exception {
        AtomicReference<Throwable> loser = new AtomicReference<>();
        AtomicInteger graphWrites = new AtomicInteger();
        Thread second = new Thread(() -> loser.set(
                catchThrowable(() -> ontologyService.editOntology(otherId, rename("Cíl")))));
        tdb2.beforeWrite(() -> {
            if (graphWrites.incrementAndGet() == 1) {
                second.start();
                awaitASessionWaitingForALock();
            }
        });

        String won = ontologyService.editOntology(id, rename("Cíl")).getGraphName();
        second.join(10_000);

        assertThat(loser.get()).isInstanceOf(OntologyAlreadyExistsException.class);
        assertThat(graphWrites).hasValue(1);
        assertThat(ontologies.findByGraphName(won).orElseThrow().getId()).isEqualTo(id);
        assertThat(tdb2.fetchGraph(won).isEmpty()).isFalse();
        assertThat(tdb2.fetchGraph(otherGraph).isEmpty()).isFalse();
    }

    private void awaitASessionWaitingForALock() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (jdbc.queryForObject("select count(*) from pg_locks where not granted", Integer.class) == 0) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("the second rename never reached the unique index");
            }
            Thread.onSpinWait();
        }
    }
}
