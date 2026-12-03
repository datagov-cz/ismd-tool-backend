package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.security.SecurityUser;
import com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.support.VocabularyCreationRequests;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowIT;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowTestBase;
import com.dia.ismdtoolbackend.utility.UniqueViolation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/** A name or IRI too long for its column is refused with that reason, on real Postgres column widths. */
@OutboxFlowIT
@Import(NkdWritePathsIntegrationTest.Beans.class)
class StoredLengthIntegrationTest extends OutboxFlowTestBase {

    private static final String USER = "user123";
    private static final String TOO_LONG = "příliš dlouh";
    /** Fits the 255-character name column, overflows the concept IRI. */
    private static final String LONG_NAME = "a".repeat(230);

    @MockitoBean private NkdSparqlClient nkdSparqlClient;
    @Autowired @Qualifier("nkdConceptService") private ConceptServiceImpl conceptService;
    @Autowired @Qualifier("nkdOntologyService") private OntologyServiceImpl ontologyService;
    @Autowired private ConceptMetadataRepository concepts;
    @Autowired private OntologyMetadataRepository ontologies;

    private String graph;
    private Long ontologyId;

    @BeforeEach
    void setUp() {
        SecurityUser user = new SecurityUser(USER, USER, List.of("ROLE_ADMIN"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
        when(nkdSparqlClient.findPublishedAmong(anyList())).thenReturn(Optional.of(Set.of()));
        var created = ontologyService.createOntology(vocabulary("Doprava"), USER);
        graph = created.getGraphName();
        ontologyId = created.getId();
    }

    @AfterEach
    void tearDown() {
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

    private ClassConceptModel clazz(String cs) {
        ClassConceptModel model = new ClassConceptModel();
        model.setConceptType("třída");
        model.setType("objekt");
        model.setOntologyGraphName(graph);
        model.setNamespace(graph);
        model.setIsPublic(true);
        model.setNameModel(name(cs));
        return model;
    }

    @Test
    void conceptCreate() {
        assertThatThrownBy(() -> conceptService.createConcept(clazz(LONG_NAME), USER))
                .isInstanceOf(ConceptValidationException.class).hasMessageContaining(TOO_LONG);
        assertThat(concepts.findByGraphName(graph)).isEmpty();
    }

    @Test
    void conceptNameLongerThanItsIriPart() {
        ClassConceptModel model = clazz("a".repeat(256));
        model.setIdentifier("kratky");

        assertThatThrownBy(() -> conceptService.createConcept(model, USER))
                .isInstanceOf(ConceptValidationException.class).hasMessageContaining(TOO_LONG);
    }

    @Test
    void bulkConceptCreate() {
        assertThatThrownBy(() -> conceptService.createConcepts(List.of(clazz("Auto"), clazz(LONG_NAME)), USER))
                .isInstanceOf(ConceptValidationException.class).hasMessageContaining(TOO_LONG);
        assertThat(concepts.findByGraphName(graph)).isEmpty();
    }

    /** The create paths report "already exists" only for this. */
    @Test
    void aDuplicateIriIsRecognisedAsAUniqueViolation_andAnOverlongOneIsNot() {
        conceptService.createConcept(clazz("Auto"), USER);
        ConceptMetadataEntity stored = concepts.findByGraphName(graph).get(0);
        ConceptMetadataEntity copy = new ConceptMetadataEntity();
        copy.setSlug("jiny-slug");
        copy.setConceptName("Auto");
        copy.setConceptIri(stored.getConceptIri());
        copy.setGraphName(graph);
        copy.setUserId(USER);
        copy.setOntologyMetadata(stored.getOntologyMetadata());

        assertThat(UniqueViolation.is(refusal(copy))).isTrue();
        copy.setConceptIri(graph + "/pojem/" + LONG_NAME);
        assertThat(UniqueViolation.is(refusal(copy))).isFalse();
    }

    private DataIntegrityViolationException refusal(ConceptMetadataEntity row) {
        return catchThrowableOfType(DataIntegrityViolationException.class, () -> concepts.saveAndFlush(row));
    }

    @Test
    void conceptRename() {
        Long id = conceptService.createConcept(clazz("Auto"), USER).getId();
        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setNameModel(name(LONG_NAME));

        assertThatThrownBy(() -> conceptService.editConcept(id, edit))
                .isInstanceOf(ConceptValidationException.class).hasMessageContaining(TOO_LONG);
        assertThat(concepts.findById(id).orElseThrow().getConceptName()).isEqualTo("Auto");
    }

    @Test
    void vocabularyCreate() {
        assertThatThrownBy(() -> ontologyService.createOntology(vocabulary("b".repeat(250)), USER))
                .isInstanceOf(OntologyValidationException.class).hasMessageContaining(TOO_LONG);
    }

    @Test
    void vocabularyCreateWithConcepts() {
        var request = new OntologyCreateWithConceptsRequestDto(vocabulary("Jiná"),
                List.of(VocabularyCreationRequests.clazz("driver", LONG_NAME)), List.of(), List.of());

        assertThatThrownBy(() -> ontologyService.createWithConcepts(request, USER))
                .isInstanceOf(ConceptValidationException.class).hasMessageContaining(TOO_LONG);
    }

    /** The new vocabulary IRI fits, one of its concepts' new IRIs doesn't: nothing may be written or deleted. */
    @Test
    void vocabularyRenameThatOverflowsAConceptIriKeepsTheGraph() {
        conceptService.createConcept(clazz("c".repeat(60)), USER);
        long stored = tdb2.fetchGraph(graph).size();
        assertThat(stored).isPositive();
        OntologyEditModel edit = new OntologyEditModel();
        edit.setNameModel(name("d".repeat(200)));

        assertThatThrownBy(() -> ontologyService.editOntology(ontologyId, edit))
                .isInstanceOf(OntologyValidationException.class).hasMessageContaining(TOO_LONG);
        assertThat(ontologies.findById(ontologyId).orElseThrow().getGraphName()).isEqualTo(graph);
        assertThat(tdb2.fetchGraph(graph).size()).isEqualTo(stored);
    }
}
