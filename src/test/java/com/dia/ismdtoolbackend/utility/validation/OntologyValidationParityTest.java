package com.dia.ismdtoolbackend.utility.validation;

import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.DescriptionModel;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.testsupport.rdf.Ttl;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import org.apache.jena.rdf.model.Model;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Map;
import java.util.stream.Stream;

import static com.dia.ismdtoolbackend.testsupport.fixtures.Texts.description;
import static com.dia.ismdtoolbackend.testsupport.fixtures.Texts.name;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The same invalid vocabulary input is refused by create ({@link OntologyInputValidator#requireValid}, whose
 * {@link ValidVocabulary} is the only input {@code OntologyModelFactory} builds from) and edit ({@link OntologyEditor}),
 * through the real entries, before anything is built or changed. The upload's side is in
 * {@code OntologyUploadValidationParityTest}.
 */
class OntologyValidationParityTest {

    private static final String IRI = "https://slovník.gov.cz/agendový/doprava";
    private static final String STORED = "<" + IRI + "> a owl:Ontology ; skos:prefLabel \"Doprava\"@cs .";

    static Stream<Arguments> invalidInput() {
        return Stream.of(
                Arguments.of("name without Czech", name(Map.of("cs", "", "en", "Transport")), null, "(cs)"),
                Arguments.of("unusable name", name(Map.of("cs", "Doprava", "en", "???")), null, "???"),
                Arguments.of("broken language tag", name(Map.of("cs", "Doprava", "x y", "z")), null, "„x y“"),
                Arguments.of("description without Czech", name("cs", "Doprava"), description("en", "Text"), "Popis"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidInput")
    void createRefuses(String rule, NameModel name, DescriptionModel description, String reason) {
        OntologyCreateModel model = new OntologyCreateModel();
        model.setNameModel(name);
        model.setDescriptionModel(description);

        assertThatThrownBy(() -> OntologyInputValidator.requireValid(model, IRI))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining(reason);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidInput")
    void editRefuses_changingNothing(String rule, NameModel name, DescriptionModel description, String reason) {
        Model model = Ttl.parse(STORED);
        Model before = Ttl.parse(STORED);
        OntologyEditModel edit = new OntologyEditModel();
        edit.setNameModel(name);
        edit.setDescriptionModel(description);

        assertThatThrownBy(() -> new OntologyEditor().editOntology(edit, model, IRI + "/", IRI))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining(reason);
        assertThat(model.isIsomorphicWith(before)).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidIri")
    void createRefusesAnInvalidIri(String iri) {
        OntologyCreateModel model = new OntologyCreateModel();
        model.setNameModel(name("cs", "Doprava"));

        assertThatThrownBy(() -> OntologyInputValidator.requireValid(model, iri))
                .isInstanceOf(OntologyValidationException.class);
    }

    @org.junit.jupiter.api.Test
    void renameRefusesATargetIriTooLongToStore() {
        Model model = Ttl.parse(STORED);
        OntologyEditModel edit = new OntologyEditModel();
        edit.setNameModel(name("cs", "d".repeat(250)));

        assertThatThrownBy(() -> new OntologyEditor().editOntology(edit, model, IRI + "/", IRI))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining("příliš dlouhé");
    }

    static Stream<String> invalidIri() {
        return Stream.of("http://example.org/doprava", "urn:x:doprava", "https://a.cz/doprava?q=1",
                "https://slovník.gov.cz/", "https://a.cz/" + "x".repeat(250));
    }
}
