package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.security.SecurityUser;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.exception.OntologyAlreadyExistsException;
import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowIT;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowTestBase;
import com.dia.ismdtoolbackend.testsupport.pg.PgTestData;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/** A name edit changes labels only, and a vocabulary edit loses no concept write made beside it. */
@OutboxFlowIT
@Import(NkdWritePathsIntegrationTest.Beans.class)
class PersistentIriIntegrationTest extends OutboxFlowTestBase {

    private static final String USER = PgTestData.USER;

    @MockitoBean private NkdSparqlClient nkdSparqlClient;
    @Autowired @Qualifier("nkdConceptService") private ConceptServiceImpl conceptService;
    @Autowired @Qualifier("nkdOntologyService") private OntologyServiceImpl ontologyService;
    @Autowired private ConceptMetadataRepository concepts;
    @Autowired private OntologyMetadataRepository ontologies;

    private Long ontologyId;
    private String graph;
    private Long autoId;
    private String autoIri;

    @BeforeEach
    void setUp() {
        logIn();
        when(nkdSparqlClient.findPublishedAmong(anyList())).thenReturn(Optional.of(Set.of()));
        var created = ontologyService.createOntology(vocabulary("Doprava"), USER);
        ontologyId = created.getId();
        graph = created.getGraphName();
        autoId = createClass("Auto");
        autoIri = concepts.findById(autoId).orElseThrow().getConceptIri();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static void logIn() {
        SecurityUser user = new SecurityUser(USER, USER, List.of("ROLE_ADMIN"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }

    private static OntologyCreateModel vocabulary(String cs) {
        OntologyCreateModel model = new OntologyCreateModel();
        model.setNamespace("https://example.org/");
        model.setNameModel(Texts.name("cs", cs));
        return model;
    }

    private Long createClass(String cs) {
        ClassConceptModel model = new ClassConceptModel();
        model.setConceptType("třída");
        model.setType("objekt");
        model.setOntologyGraphName(graph);
        model.setNamespace(graph);
        model.setIsPublic(true);
        model.setNameModel(Texts.name("cs", cs));
        return conceptService.createConcept(model, USER).getId();
    }

    private void nameConcept(Long id, String cs) {
        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setNameModel(Texts.name("cs", cs));
        conceptService.editConcept(id, edit);
    }

    private void describeConcept(Long id) {
        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setDescriptionModel(Texts.description("cs", "Popis pojmu"));
        conceptService.editConcept(id, edit);
    }

    private void describeVocabulary() {
        OntologyEditModel edit = new OntologyEditModel();
        edit.setDescriptionModel(Texts.description("cs", "Popis slovníku"));
        ontologyService.editOntology(ontologyId, edit);
    }

    private Throwable inAnotherThread(Runnable action) {
        return CompletableFuture.supplyAsync(() -> catchThrowable(() -> {
            logIn();
            action.run();
        })).orTimeout(20, TimeUnit.SECONDS).join();
    }

    @Test
    void aVocabularyNameEditMovesNothingAndKeepsItsOldNameTaken() {
        OntologyEditModel edit = new OntologyEditModel();
        edit.setNameModel(Texts.name("cs", "Silnice"));

        var edited = ontologyService.editOntology(ontologyId, edit);

        assertThat(edited.getGraphName()).isEqualTo(graph);
        assertThat(edited.getSlug()).isEqualTo("doprava");
        assertThat(edited.getName()).containsEntry("cs", "Silnice");
        assertThat(concepts.findById(autoId).orElseThrow().getGraphName()).isEqualTo(graph);
        Model stored = tdb2.fetchGraph(graph);
        assertThat(stored.contains(stored.getResource(autoIri), SKOS.inScheme, stored.getResource(graph))).isTrue();
        assertThat(tdb2.deleteCount()).isZero();
        assertThatThrownBy(() -> ontologyService.createOntology(vocabulary("Doprava"), "another-user"))
                .isInstanceOf(OntologyAlreadyExistsException.class);
        assertThat(ontologies.count()).isEqualTo(1);
    }

    @Test
    void aFreedConceptNameIsRefusedNamingTheHolder() {
        nameConcept(autoId, "Vozidlo");

        ConceptMetadataEntity row = concepts.findById(autoId).orElseThrow();
        assertThat(row.getConceptIri()).isEqualTo(autoIri);
        assertThat(row.getConceptName()).isEqualTo("Vozidlo");
        assertThatThrownBy(() -> createClass("Auto"))
                .isInstanceOf(ConceptValidationException.class)
                .hasMessageContaining("Vozidlo").hasMessageContaining(autoIri);
    }

    @Test
    void theNameOfAnotherConceptIsRefused() {
        Long other = createClass("Vlak");

        assertThatThrownBy(() -> nameConcept(other, "Auto")).isInstanceOf(ConceptValidationException.class);
        assertThat(concepts.findById(other).orElseThrow().getConceptName()).isEqualTo("Vlak");
    }

    /** The concept edit would reach the graph between the vocabulary edit's read and its whole-graph write. */
    @Test
    void aConceptEditBesideAVocabularyEditIsRefusedNotLost() {
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<Throwable> refused = new AtomicReference<>();
        tdb2.beforeWrite(() -> {
            if (writes.incrementAndGet() == 1) {
                refused.set(inAnotherThread(() -> describeConcept(autoId)));
            }
        });

        describeVocabulary();

        assertThat(refused.get()).isInstanceOf(OntologyCreationConflictException.class);
        assertThat(writes).hasValue(1);
        describeConcept(autoId);
        Model stored = tdb2.fetchGraph(graph);
        assertThat(stored.contains(stored.getResource(autoIri), DCTerms.description)).isTrue();
        assertThat(stored.contains(stored.getResource(graph), DCTerms.description)).isTrue();
    }

    @Test
    void aVocabularyEditWaitsForQueuedConceptWrites() {
        outboxConfig.setBatchSize(0);
        describeConcept(autoId);

        assertThatThrownBy(this::describeVocabulary).isInstanceOf(OntologyCreationConflictException.class);
    }
}
