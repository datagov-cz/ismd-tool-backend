package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto.AttributeDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto.ClassDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto.RelationshipDto;
import com.dia.ismdtoolbackend.controller.dto.RejectedConceptDto;
import com.dia.ismdtoolbackend.controller.dto.ai.AiConceptReferenceDto;
import com.dia.ismdtoolbackend.enums.AiTermType;
import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.models.concept.ConceptCreateModel;
import com.dia.ismdtoolbackend.models.concept.ConceptEditModel;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.service.snapshot.NkdLinkDetector;
import com.dia.ismdtoolbackend.service.snapshot.NkdLookup;
import com.dia.ismdtoolbackend.support.VocabularyCreationRequests;
import com.dia.ismdtoolbackend.testsupport.fixtures.ConceptModels;
import com.dia.ismdtoolbackend.testsupport.fixtures.EditModels;
import com.dia.ismdtoolbackend.utility.creator.ConceptCreator;
import com.dia.ismdtoolbackend.utility.detail.OntologyDetailExtractor;
import com.dia.ismdtoolbackend.utility.editor.ConceptEditor;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.StringReader;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * The same invalid value is refused by every path that writes a concept: create, bulk create, create with a new
 * vocabulary (AI), edit and upload. Creates and the edit store nothing; the upload leaves the concept out.
 */
class ConceptValidationParityTest {

    private static final String GRAPH = "https://slovník.gov.cz/agendový/999";
    private static final String IRI = GRAPH + "/pojem/pojem";
    private static final String NOT_ELI = "https://example.org/not-eli";

    /**
     * @param uploaded the same value as Turtle of the concept; null where an upload repairs or cannot carry it
     * @param ai       the same value as an AI draft; null where the draft has no such field
     */
    private record Case(String label, String expected, ConceptCreateModel create, ConceptEditModel edit,
                        String uploaded, OntologyCreateWithConceptsRequestDto ai) {
        @Override
        public String toString() {
            return label;
        }
    }

    static Stream<Case> cases() {
        Stream<Case> references = Stream.of("urn:x", "mailto:a@b.cz", "ftp://a.cz/x").flatMap(iri -> Stream.of(
                new Case("broader " + iri, "broaderConcept='" + iri,
                        ConceptModels.trida("Pojem", m -> m.setBroaderConcept(List.of(iri))),
                        EditModels.trida(m -> m.setBroaderConcept(List.of(iri))),
                        "owl:Class ; rdfs:subClassOf <" + iri + ">",
                        ai(clazz(iri(iri), null), null, null)),
                new Case("domain " + iri, "domain='" + iri,
                        ConceptModels.vlastnost("Pojem", m -> m.setDomain(iri)),
                        EditModels.vlastnost(m -> m.setDomain(iri)),
                        "owl:DatatypeProperty ; rdfs:domain <" + iri + ">",
                        ai(null, attribute(iri(iri), null), null)),
                new Case("range " + iri, "range='" + iri,
                        ConceptModels.vztah("Pojem", m -> m.setRange(iri)),
                        EditModels.vztah(m -> m.setRange(iri)),
                        "owl:ObjectProperty ; rdfs:range <" + iri + ">",
                        ai(null, null, iri(iri)))));
        return Stream.concat(references, Stream.of(
                new Case("legal source", "definingLegalSource='" + NOT_ELI,
                        ConceptModels.trida("Pojem", m -> m.setDefiningLegalSource(List.of(NOT_ELI))),
                        EditModels.trida(m -> m.setDefiningLegalSource(List.of(NOT_ELI))),
                        "owl:Class ; ofn:definující-ustanovení <" + NOT_ELI + ">",
                        ai(clazz(null, NOT_ELI), null, null)),
                new Case("exact match", "exactMatch='urn:x",
                        ConceptModels.trida("Pojem", m -> m.setExactMatch(List.of("urn:x"))),
                        EditModels.trida(m -> m.setExactMatch(List.of("urn:x"))),
                        "owl:Class ; skos:exactMatch <urn:x>", null),
                new Case("content type", "Neplatná hodnota pro typ obsahu",
                        ConceptModels.trida("Pojem", m -> m.setContentType("neznámé")),
                        EditModels.trida(m -> m.setContentType("neznámé")),
                        "owl:Class ; ofn:má-typ-obsahu-údaje"
                                + " <https://data.dia.gov.cz/zdroj/číselníky/typy-obsahu-údajů/položky/neznámé>", null),
                new Case("code list without a dataset", "chybí IRI zastřešující datové sady",
                        ConceptModels.trida("Pojem", m -> m.setCodeListIri("https://example.org/c")),
                        EditModels.trida(m -> m.setCodeListIri("https://example.org/c")), null, null),
                new Case("datatype", "dataType='to není typ'",
                        ConceptModels.vlastnost("Pojem", m -> m.setDataType("to není typ")),
                        EditModels.vlastnost(m -> m.setDataType("to není typ")),
                        "owl:DatatypeProperty ; rdfs:range \"to není typ\"",
                        ai(null, attribute(VocabularyCreationRequests.ref("vehicle"), "to není typ"), null))));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void createRefuses(Case c) {
        assertCreateRefuses(c, (operation, model) -> operation.createConcept(model, "user", NkdLookup.none()));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void bulkCreateRefuses(Case c) {
        assertCreateRefuses(c, (operation, model) -> operation.createConcepts(List.of(model), "user", NkdLookup.none()));
    }

    private static void assertCreateRefuses(Case c,
                                            BiConsumer<ConceptCreateOperation, ConceptCreateModel> path) {
        ConceptServiceFixture fixture = new ConceptServiceFixture().conceptCreator(new ConceptCreator());
        c.create().setOntologyGraphName(GRAPH);

        assertRefused(c, () -> path.accept(fixture.buildCreateOperation(), c.create()), fixture.outboxWriter());
    }

    @ParameterizedTest
    @MethodSource("cases")
    void editRefuses(Case c) {
        String kind = switch (c.edit().getConceptTypeEnum()) {
            case TRIDA -> "owl:Class";
            case VLASTNOST -> "owl:DatatypeProperty";
            default -> "owl:ObjectProperty";
        };
        Model graph = turtle(kind);

        assertThatThrownBy(() -> new ConceptEditor().editConcept(IRI, c.edit(), graph, GRAPH))
                .isInstanceOf(ConceptValidationException.class).hasMessageContaining(c.expected());
        assertThat(graph.isIsomorphicWith(turtle(kind))).as("nothing is written").isTrue();
    }

    static Stream<Case> aiCases() {
        return cases().filter(c -> c.ai() != null);
    }

    @ParameterizedTest
    @MethodSource("aiCases")
    void createWithANewVocabularyRefuses(Case c) {
        OntologyServiceFixture fixture = new OntologyServiceFixture();

        assertRefused(c, () -> fixture.createOperation().createWithConcepts(c.ai(), "user", NkdLookup.none()),
                fixture.outboxWriter());
    }

    static Stream<Case> uploadCases() {
        return cases().filter(c -> c.uploaded() != null);
    }

    @ParameterizedTest
    @MethodSource("uploadCases")
    void uploadLeavesTheConceptOut(Case c) {
        List<RejectedConceptDto> rejected = gate().findInvalid(turtle(c.uploaded()),
                Map.of(IRI, c.create().getConceptTypeEnum()), Map.of(), List.of());

        assertThat(rejected).singleElement().satisfies(concept -> {
            assertThat(concept.iri()).isEqualTo(IRI);
            assertThat(concept.reason()).contains(c.expected());
        });
    }

    /** A concept whose values cannot be read cannot be validated, so it is not imported. */
    @Test
    void uploadLeavesOutAConceptItCannotRead() {
        Model empty = ModelFactory.createDefaultModel();

        assertThat(gate().findInvalid(empty, Map.of(IRI, ConceptType.TRIDA), Map.of(), List.of()))
                .containsExactly(new RejectedConceptDto(IRI, UploadConceptGate.UNREADABLE));
    }

    private static void assertRefused(Case c, org.assertj.core.api.ThrowableAssert.ThrowingCallable path,
                                      OutboxWriter outboxWriter) {
        assertThatThrownBy(path).isInstanceOf(ConceptValidationException.class).hasMessageContaining(c.expected());
        verifyNoInteractions(outboxWriter);
    }

    private static UploadConceptGate gate() {
        ConceptServiceFixture fixture = new ConceptServiceFixture();
        return new UploadConceptGate(new OntologyDetailExtractor(fixture.conceptMetadataRepository()),
                new NkdLinkDetector(), fixture.conceptMetadataRepository(), fixture.ofnWriteGate());
    }

    /** The concept {@link #IRI} with a Czech name; {@code kindAndBody} starts with its OWL kind. */
    private static Model turtle(String kindAndBody) {
        Model model = ModelFactory.createDefaultModel();
        model.read(new StringReader("""
                @prefix owl: <http://www.w3.org/2002/07/owl#> .
                @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
                @prefix ofn: <https://slovník.gov.cz/generický/datový-slovník-ofn-slovníků/pojem/> .
                <%1$s> a owl:Ontology, skos:ConceptScheme, ofn:slovník .
                <%2$s> skos:prefLabel "Pojem"@cs ; skos:inScheme <%1$s> ; a skos:Concept, ofn:pojem, %3$s .
                """.formatted(GRAPH, IRI, kindAndBody)), null, "TTL");
        return model;
    }

    private static AiConceptReferenceDto iri(String iri) {
        return new AiConceptReferenceDto(null, iri);
    }

    private static ClassDto clazz(AiConceptReferenceDto parent, String legalAct) {
        return new ClassDto("pojem", Map.of("cs", "Pojem"), null, null, AiTermType.CLASS,
                parent == null ? List.of() : List.of(parent), legalAct);
    }

    private static AttributeDto attribute(AiConceptReferenceDto associated, String dataType) {
        return new AttributeDto("pojem", associated, Map.of("cs", "Pojem"), null, null, null, dataType);
    }

    private static OntologyCreateWithConceptsRequestDto ai(ClassDto clazz, AttributeDto attribute,
                                                           AiConceptReferenceDto range) {
        OntologyCreateWithConceptsRequestDto sample = VocabularyCreationRequests.sample();
        return new OntologyCreateWithConceptsRequestDto(sample.ontology(),
                clazz == null ? sample.classes() : List.of(clazz),
                attribute == null ? List.of() : List.of(attribute),
                range == null ? List.of() : List.of(new RelationshipDto("pojem",
                        VocabularyCreationRequests.ref("vehicle"), range, Map.of("cs", "Pojem"), null, null, null)));
    }
}
