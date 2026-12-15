package com.dia.ismdtoolbackend.utility.validation;

import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.DescriptionModel;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.testsupport.rdf.Ttl;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static com.dia.ismdtoolbackend.testsupport.fixtures.Texts.description;
import static com.dia.ismdtoolbackend.testsupport.fixtures.Texts.name;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OntologyInputValidatorTest {

    private static final String IRI = "https://slovník.gov.cz/agendový/doprava";

    private static OntologyCreateModel create(NameModel name, DescriptionModel description) {
        OntologyCreateModel model = new OntologyCreateModel();
        model.setNameModel(name);
        model.setDescriptionModel(description);
        return model;
    }

    private static OntologyEditModel edit(NameModel name, DescriptionModel description) {
        OntologyEditModel model = new OntologyEditModel();
        model.setNameModel(name);
        model.setDescriptionModel(description);
        return model;
    }

    private static Resource stored(String labels) {
        return Ttl.parse("<" + IRI + "> " + labels + " .").getResource(IRI);
    }

    private static Map<String, String> map(String... langValue) {
        Map<String, String> values = new HashMap<>();
        for (int i = 0; i < langValue.length; i += 2) values.put(langValue[i], langValue[i + 1]);
        return values;
    }

    @Nested
    class Iri {

        @ParameterizedTest
        @ValueSource(strings = {IRI, "https://example.org/a/b/doprava", "https://slovník.gov.cz/x"})
        void anHttpsIriWithAPath_isAccepted(String iri) {
            assertThat(OntologyInputValidator.iriProblems(iri)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"urn:x", "ftp://a.cz/x", "mailto:a@b.cz", "javascript:alert(1)", "https:///x",
                "invalid iri with spaces/x"})
        void aNonHttpIri_isInvalid(String iri) {
            assertThat(OntologyInputValidator.iriProblems(iri)).singleElement().asString().startsWith("Neplatné IRI");
        }

        @Test
        void http_isRefused() {
            assertThat(OntologyInputValidator.iriProblems("http://example.org/x")).singleElement().asString()
                    .contains("https://");
        }

        @ParameterizedTest
        @ValueSource(strings = {"https://a.cz/x?q=1", "https://a.cz/x#", "https://a.cz/x#y"})
        void aQueryOrFragment_isRefused(String iri) {
            assertThat(OntologyInputValidator.iriProblems(iri)).singleElement().asString().contains("? ani #");
        }

        @ParameterizedTest
        @ValueSource(strings = {"https://slovník.gov.cz/", "https://slovník.gov.cz"})
        void anIriWithoutAPath_isRefused(String iri) {
            assertThat(OntologyInputValidator.iriProblems(iri)).isNotEmpty();
        }

        @Test
        void anIriTooLongToStore_isRefused() {
            assertThat(OntologyInputValidator.iriProblems("https://a.cz/" + "x".repeat(250))).singleElement()
                    .asString().contains("příliš dlouhé");
        }
    }

    @Nested
    class Create {

        @Test
        void aCzechNameAndDescription_pass() {
            assertThatCode(() -> OntologyInputValidator.requireValid(
                    create(name(map("cs", "Doprava", "en", "Transport")), description("cs", "Popis")), IRI))
                    .doesNotThrowAnyException();
        }

        @Test
        void noPayload_isAnInputError() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid((OntologyCreateModel) null, IRI))
                    .isInstanceOf(OntologyInputException.class);
        }

        @Test
        void noName_isRequired() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(create(new NameModel(), null), null))
                    .isInstanceOf(OntologyValidationException.class)
                    .hasMessage(OntologyInputValidator.NAME_REQUIRED);
        }

        @ParameterizedTest
        @ValueSource(strings = {"en", "cs"})
        void aNameWithoutAUsableCzechValue_isRefused(String lang) {
            NameModel name = name(lang.equals("en") ? map("en", "Transport") : map("cs", "  "));
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(create(name, null), IRI))
                    .hasMessage(OntologyInputValidator.NAME_CZECH);
        }

        @Test
        void aBlankTag_standsForCzech() {
            assertThatCode(() -> OntologyInputValidator.requireValid(create(name("", "Doprava"), null), IRI))
                    .doesNotThrowAnyException();
        }

        @Test
        void aNameWithoutALetterOrDigit_isRefused_andItsIriIsNotJudged() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(create(name("cs", "???"), null),
                    "https://slovník.gov.cz/unnamed?"))
                    .hasMessageContaining("???")
                    .hasMessageNotContaining("IRI");
        }

        @Test
        void aDescriptionWithoutCzech_isRefused() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(
                    create(name("cs", "Doprava"), description("en", "Text")), IRI))
                    .hasMessage(OntologyInputValidator.DESCRIPTION_CZECH);
        }

        @Test
        void aBrokenLanguageTag_isRefused() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(
                    create(name(map("cs", "Doprava", "x y", "foo")), description(map("cs", "P", "1x", "q"))), IRI))
                    .hasMessageContaining("„x y“")
                    .hasMessageContaining("„1x“");
        }

        @Test
        void everyProblemIsNamedInOneMessage() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(
                    create(name("cs", "Doprava"), description("en", "Text")), "http://example.org/doprava"))
                    .hasMessageContaining("https://")
                    .hasMessageContaining(OntologyInputValidator.DESCRIPTION_CZECH);
        }
    }

    @Nested
    class Edit {

        private final Resource stored = stored("skos:prefLabel \"Doprava\"@cs ; dct:description \"Popis\"@cs");

        @Test
        void anEnglishNameNextToTheStoredCzechOne_passes() {
            assertThatCode(() -> OntologyInputValidator.requireValid(edit(name("en", "Transport"), null), stored, IRI))
                    .doesNotThrowAnyException();
        }

        @ParameterizedTest
        @ValueSource(strings = {"", " "})
        void blankingTheCzechName_isRefused(String blank) {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(edit(name("cs", blank), null), stored, IRI))
                    .isInstanceOf(OntologyValidationException.class)
                    .hasMessage(OntologyInputValidator.NAME_REQUIRED);
        }

        @Test
        void blankingTheCzechNameNextToAnotherLanguage_isRefused() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(
                    edit(name(map("cs", "", "en", "Transport")), null), stored, IRI))
                    .hasMessage(OntologyInputValidator.NAME_CZECH);
        }

        @Test
        void anEmptyNameMap_changesNothing() {
            assertThatCode(() -> OntologyInputValidator.requireValid(edit(name(Map.of()), null), stored, IRI))
                    .doesNotThrowAnyException();
        }

        @Test
        void aDescriptionLeftWithoutCzech_isRefused() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(
                    edit(null, description(map("cs", "", "en", "Text"))), stored, IRI))
                    .hasMessage(OntologyInputValidator.DESCRIPTION_CZECH);
        }

        @Test
        void anEmptyDescriptionMap_clearsIt() {
            assertThatCode(() -> OntologyInputValidator.requireValid(edit(null, description(Map.of())), stored, IRI))
                    .doesNotThrowAnyException();
        }

        @Test
        void anEnglishDescriptionNextToTheStoredCzechOne_passes() {
            assertThatCode(() -> OntologyInputValidator.requireValid(edit(null, description("en", "Text")), stored, IRI))
                    .doesNotThrowAnyException();
        }

        @Test
        void aBrokenLanguageTag_isRefused() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(
                    edit(name(map("cs", "Doprava", "x y", "foo")), null), stored, IRI))
                    .hasMessageContaining("„x y“");
        }

        @Test
        void anUnusableName_isRefused() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(
                    edit(name(map("cs", "Doprava", "en", "___")), null), stored, IRI))
                    .hasMessageContaining("___");
        }

        @Test
        void theNewIriOfARename_isJudged_theStoredOneIsNot() {
            Resource httpVocabulary = Ttl.parse("<http://example.org/old> skos:prefLabel \"Doprava\"@cs .")
                    .getResource("http://example.org/old");

            assertThatCode(() -> OntologyInputValidator.requireValid(edit(name("en", "Transport"), null),
                    httpVocabulary, "http://example.org/old")).doesNotThrowAnyException();
            assertThatThrownBy(() -> OntologyInputValidator.requireValid(edit(name("cs", "Silnice"), null),
                    httpVocabulary, "http://example.org/silnice")).hasMessageContaining("https://");
        }

        @Test
        void noPayload_isAnInputError() {
            assertThatThrownBy(() -> OntologyInputValidator.requireValid((OntologyEditModel) null, stored, IRI))
                    .isInstanceOf(OntologyInputException.class);
        }
    }

    @Nested
    class Upload {

        private static Model file(String turtle) {
            return Ttl.parse(turtle);
        }

        @Test
        void aVocabularyWithACzechNameAndDescription_passes() {
            Model model = file("<" + IRI + "> a owl:Ontology, skos:ConceptScheme ; skos:prefLabel \"Doprava\"@cs, "
                    + "\"Transport\"@en ; dct:description \"Popis\"@cs .");
            assertThatCode(() -> OntologyInputValidator.validateUploaded(model, IRI)).doesNotThrowAnyException();
        }

        @Test
        void anUntaggedName_countsAsCzech() {
            Model model = file("<" + IRI + "> a owl:Ontology ; skos:prefLabel \"Doprava\" .");
            assertThatCode(() -> OntologyInputValidator.validateUploaded(model, IRI)).doesNotThrowAnyException();
        }

        @Test
        void noName_isRefused() {
            Model model = file("<" + IRI + "> a owl:Ontology .");
            assertThatThrownBy(() -> OntologyInputValidator.validateUploaded(model, IRI))
                    .hasMessage(OntologyInputValidator.NAME_REQUIRED);
        }

        @Test
        void anEnglishNameOnly_isRefused() {
            Model model = file("<" + IRI + "> a owl:Ontology ; skos:prefLabel \"Transport\"@en .");
            assertThatThrownBy(() -> OntologyInputValidator.validateUploaded(model, IRI))
                    .hasMessage(OntologyInputValidator.NAME_CZECH);
        }

        @Test
        void anEnglishDescriptionOnly_isRefused() {
            Model model = file("<" + IRI + "> a owl:Ontology ; skos:prefLabel \"Doprava\"@cs ; "
                    + "dct:description \"Text\"@en .");
            assertThatThrownBy(() -> OntologyInputValidator.validateUploaded(model, IRI))
                    .hasMessage(OntologyInputValidator.DESCRIPTION_CZECH);
        }

        @Test
        void anUnusableName_isRefused() {
            Model model = file("<" + IRI + "> a owl:Ontology ; skos:prefLabel \"Doprava\"@cs, \"???\"@en .");
            assertThatThrownBy(() -> OntologyInputValidator.validateUploaded(model, IRI)).hasMessageContaining("???");
        }

        @ParameterizedTest
        @ValueSource(strings = {"urn:x:doprava", "http://example.org/doprava"})
        void aVocabularyIriThatIsNotHttps_isRefused(String iri) {
            Model model = file("<" + iri + "> a owl:Ontology ; skos:prefLabel \"Doprava\"@cs .");
            assertThatThrownBy(() -> OntologyInputValidator.validateUploaded(model, iri))
                    .isInstanceOf(OntologyValidationException.class);
        }

        @Test
        void twoVocabularies_areRefused_namingBoth() {
            String other = "https://slovník.gov.cz/agendový/silnice";
            Model model = file("<" + IRI + "> a owl:Ontology ; skos:prefLabel \"Doprava\"@cs . <" + other
                    + "> a skos:ConceptScheme .");
            assertThatThrownBy(() -> OntologyInputValidator.validateUploaded(model, IRI))
                    .hasMessageContaining(IRI)
                    .hasMessageContaining(other);
        }

        @Test
        void oneVocabularyTypedBothWays_isOne() {
            Model model = file("<" + IRI + "> a owl:Ontology, skos:ConceptScheme ; skos:prefLabel \"Doprava\"@cs .");
            assertThatCode(() -> OntologyInputValidator.validateUploaded(model, IRI)).doesNotThrowAnyException();
        }
    }
}
