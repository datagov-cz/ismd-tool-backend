package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.security.SecurityUser;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowIT;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowTestBase;
import com.dia.ismdtoolbackend.testsupport.pg.PgTestData;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/** A vocabulary rename gives each concept the same new IRI in its row and in the graph, however the IRI was made. */
@OutboxFlowIT
@Import(NkdWritePathsIntegrationTest.Beans.class)
class VocabularyRenameConceptIrisIntegrationTest extends OutboxFlowTestBase {

    private static final String USER = PgTestData.USER;
    private static final String NEW_GRAPH = "https://example.org/silnice";

    @MockitoBean private NkdSparqlClient nkdSparqlClient;
    @Autowired @Qualifier("nkdConceptService") private ConceptServiceImpl conceptService;
    @Autowired @Qualifier("nkdOntologyService") private OntologyServiceImpl ontologyService;
    @Autowired private ConceptMetadataRepository concepts;
    @Autowired private OntologyMetadataRepository ontologies;
    @Autowired private PgTestData data;

    private Long ontologyId;
    private String graph;

    @BeforeEach
    void setUp() {
        SecurityUser user = new SecurityUser(USER, USER, List.of("ROLE_ADMIN"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
        when(nkdSparqlClient.findPublishedAmong(anyList())).thenReturn(Optional.of(Set.of()));
        OntologyCreateModel vocabulary = new OntologyCreateModel();
        vocabulary.setNamespace("https://example.org/");
        vocabulary.setNameModel(name("Doprava"));
        var created = ontologyService.createOntology(vocabulary, USER);
        ontologyId = created.getId();
        graph = created.getGraphName();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static NameModel name(String cs) {
        return Texts.name("cs", cs);
    }

    private void rename() {
        OntologyEditModel edit = new OntologyEditModel();
        edit.setNameModel(name("Silnice"));
        assertThat(ontologyService.editOntology(ontologyId, edit).getGraphName()).isEqualTo(NEW_GRAPH);
    }

    private Long createClass(String cs, String identifier) {
        ClassConceptModel model = new ClassConceptModel();
        model.setConceptType("třída");
        model.setType("objekt");
        model.setOntologyGraphName(graph);
        model.setNamespace(graph);
        model.setIsPublic(true);
        model.setNameModel(name(cs));
        model.setIdentifier(identifier);
        return conceptService.createConcept(model, USER).getId();
    }

    /** A concept as an upload stores it: its row's name is the last segment of its IRI. */
    private Long uploadedClass(String iri) {
        Model model = tdb2.fetchGraph(graph);
        model.createResource(iri)
                .addProperty(RDF.type, SKOS.Concept)
                .addProperty(RDF.type, OWL2.Class)
                .addProperty(RDF.type, model.createResource(OfnIris.POJEM))
                .addProperty(SKOS.inScheme, model.createResource(graph))
                .addProperty(SKOS.prefLabel, "Název " + iri.length(), "cs");
        tdb2.saveOntologyModel(graph, model);
        return data.createConcept(ontologies.findById(ontologyId).orElseThrow(), iri,
                iri.substring(iri.lastIndexOf('/') + 1), ConceptType.TRIDA).getId();
    }

    private String iriOf(Long conceptId) {
        ConceptMetadataEntity row = concepts.findById(conceptId).orElseThrow();
        assertThat(row.getGraphName()).isEqualTo(NEW_GRAPH);
        return row.getConceptIri();
    }

    private void assertRowsMatchTheGraph() {
        assertThat(concepts.findByGraphName(NEW_GRAPH).stream().map(ConceptMetadataEntity::getConceptIri))
                .containsExactlyInAnyOrderElementsOf(tdb2.fetchGraph(NEW_GRAPH)
                        .listSubjectsWithProperty(RDF.type, SKOS.Concept).mapWith(Resource::getURI).toList());
    }

    @Test
    void aConceptWithAnIriFromItsIdentifier_staysEditable() {
        Long id = createClass("Řidič vozidla", "ridic-1");

        rename();

        assertThat(iriOf(id)).isEqualTo(NEW_GRAPH + "/pojem/ridic-1");
        assertRowsMatchTheGraph();
        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setDescriptionModel(Texts.description("cs", "Popis"));
        conceptService.editConcept(id, edit);
        assertThat(tdb2.fetchGraph(NEW_GRAPH).getResource(NEW_GRAPH + "/pojem/ridic-1")
                .hasProperty(DCTerms.description)).isTrue();
    }

    @Test
    void uploadedConceptsKeepTheirPathBelowTheVocabulary() {
        Long direct = uploadedClass(graph + "/Vozidlo");
        Long nested = uploadedClass(graph + "/třídy/Řidič_2");
        Long ordinary = createClass("Auto", null);

        rename();

        assertThat(iriOf(direct)).isEqualTo(NEW_GRAPH + "/Vozidlo");
        assertThat(iriOf(nested)).isEqualTo(NEW_GRAPH + "/třídy/Řidič_2");
        assertThat(iriOf(ordinary)).isEqualTo(NEW_GRAPH + "/pojem/auto");
        assertRowsMatchTheGraph();
    }

    /** Their names sanitize to one IRI segment, so IRIs built from the names would collide. */
    @Test
    void conceptsWithTheSameNameAndDifferentIris_doNotCollide() {
        createClass("Řidič", "ridic-1");
        createClass("Řidič", "ridic-2");

        rename();

        assertRowsMatchTheGraph();
    }
}
