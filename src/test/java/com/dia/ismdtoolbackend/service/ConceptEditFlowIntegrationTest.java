package com.dia.ismdtoolbackend.service;

import com.dia.ismdtoolbackend.testsupport.security.SignedInAdmin;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ConceptMetadataModel;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.service.impl.ConceptServiceFixture;
import com.dia.ismdtoolbackend.service.impl.ConceptServiceImpl;
import com.dia.ismdtoolbackend.utility.editor.ConceptEditor;
import com.dia.ismdtoolbackend.enums.ConceptType;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * End-to-end edit flow with the REAL ConceptEditor (and its real validator and
 * field updaters) wired into ConceptServiceImpl. Only the persistence boundary
 * (repositories, Fuseki, mapper) is mocked. This catches wiring regressions that
 * the layer-isolated tests (which mock the editor) cannot — e.g. a valid edit
 * actually producing the enqueued change set, and an invalid edit producing a 400 with no write.
 */
@ExtendWith(MockitoExtension.class)
@ExtendWith(SignedInAdmin.class)
class ConceptEditFlowIntegrationTest {

    private ConceptMetadataRepository conceptMetadataRepository;
    private OutboxWriter outboxWriter;
    private ConceptServiceImpl conceptService;

    private static final Long CONCEPT_ID = 1L;
    private static final String GRAPH_NAME = "http://example.org/test-ontology";
    private static final String CONCEPT_IRI = GRAPH_NAME + "/pojem/test-concept";
    private static final String VALID_ELI =
            "https://opendata.eselpoint.gov.cz/esel-esb/eli/cz/sb/2006/187";

    @BeforeEach
    void setUp() {
        // Real editor — the whole point of this test. The fixture's real link detector finds no external
        // NKD links in these models, so the link reconcile is a no-op.
        ConceptServiceFixture fixture = new ConceptServiceFixture().conceptEditor(new ConceptEditor());
        conceptMetadataRepository = fixture.conceptMetadataRepository();
        outboxWriter = fixture.outboxWriter();
        JenaTDB2Repository jenaTDB2Repository = fixture.jenaTDB2Repository();
        conceptService = fixture.build();

        Model model = ModelFactory.createDefaultModel();
        Resource concept = model.createResource(CONCEPT_IRI);
        // An OFN-shaped Třída as the create path writes it: the write gate checks the edited concept.
        concept.addProperty(SKOS.prefLabel, model.createLiteral("Test Concept", "cs"));
        concept.addProperty(SKOS.inScheme, model.createResource(GRAPH_NAME));
        concept.addProperty(RDF.type, SKOS.Concept);
        concept.addProperty(RDF.type, model.createResource(OfnIris.POJEM));
        concept.addProperty(RDF.type, OWL2.Class);
        concept.addProperty(RDF.type, OWL2.Class);

        ConceptMetadataEntity entity = new ConceptMetadataEntity();
        entity.setId(CONCEPT_ID);
        entity.setConceptIri(CONCEPT_IRI);
        entity.setConceptName("Test Concept");
        entity.setConceptType(ConceptType.TRIDA);
        entity.setGraphName(GRAPH_NAME);
        entity.setUserId("user123");
        OntologyMetadataEntity vocabulary = new OntologyMetadataEntity();
        vocabulary.setId(1L);
        vocabulary.setGraphName(GRAPH_NAME);
        entity.setOntologyMetadata(vocabulary);

        when(conceptMetadataRepository.findWithLockById(CONCEPT_ID)).thenReturn(Optional.of(entity));
        when(jenaTDB2Repository.fetchGraph(GRAPH_NAME)).thenReturn(model);
    }

    /** The edit passes validation and its metadata row saves. */
    private void givenEditCommits() {
        when(conceptMetadataRepository.save(any(ConceptMetadataEntity.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private ClassConceptEditModel editModel() {
        ClassConceptEditModel m = new ClassConceptEditModel();
        m.setConceptType("TRIDA");
        return m;
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Set<Statement>> statements() {
        return ArgumentCaptor.forClass(Set.class);
    }

    @Test
    void validEdit_enqueuesChangeSetAndPersists() {
        ClassConceptEditModel m = editModel();
        // change the description (no name change → no IRI rename)
        var desc = new com.dia.ismdtoolbackend.models.DescriptionModel();
        desc.setDescription(Map.of("cs", "Nový popis"));
        m.setDescriptionModel(desc);
        m.setPrivacyProvisions(List.of(VALID_ELI));
        m.setIsPublic(Boolean.FALSE);
        givenEditCommits();

        conceptService.editConcept(CONCEPT_ID, m);

        // the real editor produced the change set, and the service enqueued it
        ArgumentCaptor<Set<Statement>> added = statements();
        verify(outboxWriter).enqueueUpsert(eq(GRAPH_NAME), eq(CONCEPT_IRI), anySet(), added.capture());

        Model addedModel = ModelFactory.createDefaultModel().add(List.copyOf(added.getValue()));
        Resource concept = addedModel.getResource(CONCEPT_IRI);
        Property descProp = addedModel.createProperty("http://purl.org/dc/terms/description");
        assertThat(concept.hasProperty(descProp, addedModel.createLiteral("Nový popis", "cs")))
                .as("the new description must be written")
                .isTrue();
        Property provisionProp = addedModel.createProperty(com.dia.ismdtoolbackend.ofn.OfnIris.USTANOVENI_NEVEREJNOST);
        assertThat(concept.hasProperty(provisionProp, addedModel.createResource(VALID_ELI)))
                .as("privacy provision must be written end-to-end")
                .isTrue();
        verify(conceptMetadataRepository).save(any());
    }

    @Test
    void invalidEdit_rejectedAs400_withNoWrite() {
        ClassConceptEditModel m = editModel();
        m.setExactMatch(List.of("not-a-valid-iri"));   // real validator rejects this

        ConceptValidationException ex = assertThatExceptionOfType(ConceptValidationException.class)
                .isThrownBy(() -> conceptService.editConcept(CONCEPT_ID, m))
                .actual();

        assertThat(ex).as(ex.getMessage()).hasMessageContaining("exactMatch");
        // no persistence on rejection — atomic
        verifyNoInteractions(outboxWriter);
        verify(conceptMetadataRepository, never()).save(any());
    }

    @Test
    void nameChangeEdit_renamesIriEndToEnd() {
        ClassConceptEditModel m = editModel();
        NameModel newName = new NameModel();
        newName.setName(Map.of("cs", "Nový název"));
        m.setNameModel(newName);
        givenEditCommits();

        conceptService.editConcept(CONCEPT_ID, m);

        // the row is keyed on the pre-edit IRI
        ArgumentCaptor<Set<Statement>> removed = statements();
        ArgumentCaptor<Set<Statement>> added = statements();
        verify(outboxWriter).enqueueUpsert(eq(GRAPH_NAME), eq(CONCEPT_IRI), removed.capture(), added.capture());

        // the old IRI no longer carries the prefLabel (it moved to the new IRI)
        assertThat(removed.getValue().stream().anyMatch(st ->
                        st.getSubject().isURIResource() && CONCEPT_IRI.equals(st.getSubject().getURI())
                                && SKOS.prefLabel.equals(st.getPredicate())))
                .as("after rename, the old IRI's prefLabel must be removed")
                .isTrue();
        assertThat(added.getValue().stream().noneMatch(st ->
                        st.getSubject().isURIResource() && CONCEPT_IRI.equals(st.getSubject().getURI())))
                .as("after rename, nothing may be re-added under the old IRI")
                .isTrue();
        // The metadata row and the RDF agree on the IRI derived from the new name.
        ArgumentCaptor<ConceptMetadataEntity> saved = ArgumentCaptor.forClass(ConceptMetadataEntity.class);
        verify(conceptMetadataRepository).save(saved.capture());
        String newIri = saved.getValue().getConceptIri();
        assertThat(newIri).as(newIri).endsWith("/nový-název");
        Model addedModel = ModelFactory.createDefaultModel().add(List.copyOf(added.getValue()));
        assertThat(addedModel.contains(addedModel.createResource(newIri),
                        SKOS.prefLabel, addedModel.createLiteral("Nový název", "cs")))
                .as("the new name must be added under the new IRI")
                .isTrue();
    }
}
