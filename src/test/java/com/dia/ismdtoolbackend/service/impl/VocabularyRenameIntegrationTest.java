package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.security.SecurityUser;
import com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto;
import com.dia.ismdtoolbackend.exception.OntologyAlreadyExistsException;
import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import com.dia.ismdtoolbackend.exception.OntologyUploadInProgressException;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.support.VocabularyCreationRequests;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowIT;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowTestBase;
import org.apache.jena.rdf.model.Model;
import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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
    @Autowired private VocabularyLock vocabularyLock;
    @Autowired private PlatformTransactionManager transactionManager;

    private Long id;
    private String graph;
    private Long otherId;
    private String otherGraph;

    @BeforeEach
    void setUp() {
        SecurityUser user = new SecurityUser(USER, USER, List.of("ROLE_USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
        var created = ontologyService.createOntology(vocabulary("První"), USER);
        id = created.getId();
        graph = created.getGraphName();
        var other = ontologyService.createOntology(vocabulary("Druhý"), "another-user");
        otherId = other.getId();
        otherGraph = other.getGraphName();
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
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

    @Test
    void concurrentRenamesToOneNameHaveOneWinner() throws Exception {
        AtomicInteger graphWrites = new AtomicInteger();
        AtomicReference<Throwable> loser = new AtomicReference<>();
        tdb2.beforeWrite(() -> {
            if (graphWrites.incrementAndGet() == 1) {
                loser.set(inAnotherThread(() -> ontologyService.editOntology(otherId, rename("Cíl"))));
            }
        });

        String won = ontologyService.editOntology(id, rename("Cíl")).getGraphName();

        assertThat(loser.get()).isInstanceOf(OntologyCreationConflictException.class);
        assertThat(graphWrites).hasValue(1);
        assertThat(ontologies.findByGraphName(won).orElseThrow().getId()).isEqualTo(id);
        assertThat(tdb2.fetchGraph(otherGraph).isEmpty()).isFalse();
    }

    /** What an upload of either IRI meets while the rename writes its graph. */
    @Test
    void bothIrisAreClaimedUntilTheRenameIsDone() throws Exception {
        AtomicReference<Throwable> newIri = new AtomicReference<>();
        AtomicReference<Throwable> oldIri = new AtomicReference<>();
        tdb2.afterWrite(() -> {
            newIri.set(inAnotherThread(() -> vocabularyLock.claim("https://example.org/cíl").close()));
            oldIri.set(inAnotherThread(() -> vocabularyLock.claim(graph).close()));
        });

        String renamed = ontologyService.editOntology(id, rename("Cíl")).getGraphName();

        assertThat(renamed).isEqualTo("https://example.org/cíl");
        assertThat(newIri.get()).isInstanceOf(OntologyUploadInProgressException.class);
        assertThat(oldIri.get()).isInstanceOf(OntologyUploadInProgressException.class);
        assertThat(tdb2.fetchGraph(graph).isEmpty()).isTrue();
        vocabularyLock.claim(renamed).close();
        vocabularyLock.claim(graph).close();
    }

    /** The transaction fails after the new graph is saved. */
    @Test
    void aRolledBackRenameKeepsTheOldGraphAndFreesTheIris() {
        TransactionTemplate template = new TransactionTemplate(transactionManager);

        template.executeWithoutResult(status -> {
            ontologyService.editOntology(id, rename("Cíl"));
            status.setRollbackOnly();
        });

        assertThat(ontologies.findById(id).orElseThrow().getGraphName()).isEqualTo(graph);
        assertThat(tdb2.fetchGraph(graph).isEmpty()).isFalse();
        assertThat(tdb2.fetchGraph("https://example.org/cíl").isEmpty()).isTrue();
        vocabularyLock.claim("https://example.org/cíl").close();
    }

    @Test
    void aRenameOrCreateDuringAnUploadOfThatIriIsRefusedBeforeAnyWrite() {
        long rows = ontologies.count();
        try (VocabularyLock.Claim upload = vocabularyLock.claim("https://example.org/cíl")) {
            assertThat(upload).isNotNull();
            assertThatThrownBy(() -> ontologyService.editOntology(id, rename("Cíl")))
                    .isInstanceOf(OntologyCreationConflictException.class);
            assertThatThrownBy(() -> ontologyService.createOntology(vocabulary("Cíl"), USER))
                    .isInstanceOf(OntologyCreationConflictException.class);
            var sample = VocabularyCreationRequests.sample();
            var request = new OntologyCreateWithConceptsRequestDto(vocabulary("Cíl"), sample.classes(),
                    sample.attributes(), sample.relationships());
            assertThatThrownBy(() -> ontologyService.createWithConcepts(request, USER))
                    .isInstanceOf(OntologyCreationConflictException.class);
        }
        assertThat(ontologies.count()).isEqualTo(rows);
        assertThat(tdb2.fetchGraph("https://example.org/cíl").isEmpty()).isTrue();
        assertThat(ontologyService.createOntology(vocabulary("Cíl"), USER).getGraphName())
                .isEqualTo("https://example.org/cíl");
    }

    private static Throwable inAnotherThread(ThrowableAssert.ThrowingCallable action) {
        return CompletableFuture.supplyAsync(() -> catchThrowable(action)).orTimeout(10, TimeUnit.SECONDS).join();
    }
}
