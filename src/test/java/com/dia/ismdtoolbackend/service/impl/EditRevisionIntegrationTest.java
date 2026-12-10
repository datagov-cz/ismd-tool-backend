package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.security.SecurityUser;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.EditConflictException;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.models.concept.ConceptMetadataModel;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowIT;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowTestBase;
import com.dia.ismdtoolbackend.testsupport.pg.PgTestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/** Two tabs editing one concept or one vocabulary: the second save against a stale revision is refused, on real Postgres. */
@OutboxFlowIT
@Import(NkdWritePathsIntegrationTest.Beans.class)
class EditRevisionIntegrationTest extends OutboxFlowTestBase {

    private static final String GRAPH = "https://slovnik.gov.cz/g";
    private static final String USER = "user123";

    @MockitoBean private NkdSparqlClient nkdSparqlClient;
    @Autowired @Qualifier("nkdConceptService") private ConceptServiceImpl conceptService;
    @Autowired @Qualifier("nkdOntologyService") private OntologyServiceImpl ontologyService;
    @Autowired private ConceptMetadataRepository concepts;
    @Autowired private OntologyMetadataRepository ontologies;
    @Autowired private PgTestData data;

    private OntologyMetadataEntity ontology;

    @BeforeEach
    void setUp() {
        SecurityUser user = new SecurityUser(USER, USER, List.of("ROLE_ADMIN"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        when(nkdSparqlClient.findPublishedAmong(anyList())).thenReturn(Optional.of(Set.of()));
        ontology = data.createOntology("g-ontology", GRAPH, USER, false);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
    }

    private static NameModel name(String cs) {
        NameModel model = new NameModel();
        model.setName(Map.of("cs", cs));
        return model;
    }

    private Long storedClass() {
        ClassConceptModel m = new ClassConceptModel();
        m.setConceptType("třída");
        m.setOntologyGraphName(GRAPH);
        m.setNamespace(GRAPH);
        m.setNameModel(name("Osoba"));
        return conceptService.createConcept(m, USER).getId();
    }

    private static ClassConceptEditModel classEdit(String cs, Long expectedRevision) {
        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setNameModel(name(cs));
        edit.setExpectedRevision(expectedRevision);
        return edit;
    }

    private long conceptRevision(Long id) {
        return concepts.findRevisionById(id).orElseThrow();
    }

    @Test
    void conceptSecondTabSaveIsRefusedAndKeepsTheFirst() {
        Long id = storedClass();
        long loaded = conceptRevision(id);

        ConceptMetadataModel first = conceptService.editConcept(id, classEdit("Osoba první", loaded));
        assertThat(first.getRevision()).isEqualTo(loaded + 1);

        assertThatThrownBy(() -> conceptService.editConcept(id, classEdit("Osoba druhá", loaded)))
                .isInstanceOf(EditConflictException.class);
        ConceptMetadataEntity stored = concepts.findById(id).orElseThrow();
        assertThat(stored.getConceptName()).isEqualTo("Osoba první");
        assertThat(conceptRevision(id)).isEqualTo(loaded + 1);
    }

    @Test
    void conceptSaveWithTheReturnedRevisionGoesThrough() {
        Long id = storedClass();
        ConceptMetadataModel first = conceptService.editConcept(id, classEdit("Osoba A", conceptRevision(id)));

        ConceptMetadataModel second = conceptService.editConcept(id, classEdit("Osoba B", first.getRevision()));

        assertThat(second.getRevision()).isEqualTo(first.getRevision() + 1);
        assertThat(concepts.findById(id).orElseThrow().getConceptName()).isEqualTo("Osoba B");
    }

    @Test
    void conceptEditWithoutRevisionIsNotCheckedButMovesTheRevision() {
        Long id = storedClass();
        long loaded = conceptRevision(id);

        conceptService.editConcept(id, classEdit("Osoba jinde", null));

        assertThat(conceptRevision(id)).isEqualTo(loaded + 1);
        assertThatThrownBy(() -> conceptService.editConcept(id, classEdit("Osoba z formuláře", loaded)))
                .isInstanceOf(EditConflictException.class);
    }

    private OntologyEditModel vocabularyEdit(String cs, Long expectedRevision) {
        OntologyEditModel edit = new OntologyEditModel();
        edit.setNameModel(name(cs));
        edit.setExpectedRevision(expectedRevision);
        return edit;
    }

    private long vocabularyRevision() {
        return ontologies.findRevisionById(ontology.getId()).orElseThrow();
    }

    @Test
    void vocabularySecondTabSaveIsRefused() {
        storedClass();
        long loaded = vocabularyRevision();

        var first = ontologyService.editOntology(ontology.getId(), vocabularyEdit("Slovník první", loaded));
        assertThat(first.getRevision()).isEqualTo(loaded + 1);

        assertThatThrownBy(() -> ontologyService.editOntology(ontology.getId(),
                vocabularyEdit("Slovník druhý", loaded)))
                .isInstanceOf(EditConflictException.class);
        assertThat(vocabularyRevision()).isEqualTo(loaded + 1);
    }

    @Test
    void aConceptEditDoesNotMoveTheVocabularyRevision() {
        Long id = storedClass();
        long loaded = vocabularyRevision();

        conceptService.editConcept(id, classEdit("Osoba upravená", conceptRevision(id)));

        assertThat(vocabularyRevision()).isEqualTo(loaded);
        ontologyService.editOntology(ontology.getId(), vocabularyEdit("Slovník", loaded));
        assertThat(vocabularyRevision()).isEqualTo(loaded + 1);
    }
}
