package com.dia.ismdtoolbackend.utility.validation;

import com.dia.ismdtoolbackend.models.concept.PropertyConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.RelationshipConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.models.concept.DigitalObjectModel;
import com.dia.ismdtoolbackend.models.concept.PropertyConceptModel;
import com.dia.ismdtoolbackend.models.concept.RelationshipConceptModel;
import com.dia.ismdtoolbackend.models.concept.ConceptEditModel;
import com.dia.ismdtoolbackend.testsupport.fixtures.EditModels;
import com.dia.ismdtoolbackend.utility.validation.ConceptInputValidator.InvalidInput;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.testsupport.fixtures.ConceptModels;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import org.apache.jena.vocabulary.DCTerms;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.NullSource;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * One rule set, both verbs. The parity tests are the point of this class: the same
 * payload must be accepted or rejected identically whether it arrives as a create or
 * an edit — create used to silently drop values that edit rejected with a 400.
 */
class ConceptInputValidatorTest {

    private static final String VALID_FRAGMENT =
            "https://opendata.eselpoint.gov.cz/esel-esb/eli/cz/sb/2006/187/2024-01-01/dokument/norma/cast_1";
    private static final String VALID_LAW =
            "https://opendata.eselpoint.gov.cz/esel-esb/eli/cz/sb/2006/187";
    private static final String LEGACY_HOST =
            "https://opendata.eselpoint.cz/esel-esb/eli/cz/sb/2006/187";
    private static final String BAD_ELI = "http://example.org/not-eli";

    private static ClassConceptModel createModel() {
        ClassConceptModel m = ConceptModels.trida("Pojem");
        m.setConceptType("TRIDA");
        return m;
    }

    private static ClassConceptEditModel editModel() {
        ClassConceptEditModel m = new ClassConceptEditModel();
        m.setConceptType("TRIDA");
        return m;
    }

    /** Validates an edit of a stored concept that has no values of its own. */
    private static List<InvalidInput> validateEdit(ConceptEditModel m) {
        return ConceptInputValidator.validate(m,
                ModelFactory.createDefaultModel().createResource("https://slovník.gov.cz/test/pojem/a"));
    }

    private static List<String> fields(List<InvalidInput> problems) {
        List<String> out = new ArrayList<>();
        for (InvalidInput p : problems) out.add(p.field());
        return out;
    }

    private static DigitalObjectModel doc(String url) {
        DigitalObjectModel d = new DigitalObjectModel();
        d.setUrl(url);
        return d;
    }

    /** A concept reference is an IRI or a 400: text is never turned into one, and nothing unsafe enters SPARQL. */
    @Nested
    class ConceptReferences {

        private static final String CLASS = "https://slovník.gov.cz/datový/test/pojem/osoba";

        @Test
        void iriReferencesAreAcceptedOnEveryTypeAndVerb() {
            RelationshipConceptModel rel = ConceptModels.vztah("Pojem");
            rel.setConceptType("VZTAH");
            rel.setDomain(CLASS);
            rel.setRange(CLASS);
            rel.setSuperRelation(List.of(CLASS));
            PropertyConceptEditModel prop = new PropertyConceptEditModel();
            prop.setConceptType("VLASTNOST");
            prop.setDomain(CLASS);
            prop.setSuperProperty(List.of(CLASS));
            ClassConceptModel cls = createModel();
            cls.setBroaderConcept(List.of(CLASS));

            assertThat(ConceptInputValidator.validate(rel)).isEmpty();
            assertThat(validateEdit(prop)).isEmpty();
            assertThat(ConceptInputValidator.validate(cls)).isEmpty();
        }

        @Test
        void aLabelInsteadOfAnIriIsRejectedOnEveryReferenceField() {
            RelationshipConceptEditModel rel = new RelationshipConceptEditModel();
            rel.setConceptType("VZTAH");
            rel.setDomain("Osoba");
            rel.setRange("Vozidlo");
            rel.setSuperRelation(List.of("vlastní"));
            ClassConceptEditModel cls = editModel();
            cls.setBroaderConcept(List.of("Osoba"));
            PropertyConceptModel prop = ConceptModels.vlastnost("Pojem");
            prop.setConceptType("VLASTNOST");
            prop.setDomain("Osoba");
            prop.setSuperProperty(List.of("jméno"));

            assertThat(fields(validateEdit(rel))).containsExactly("domain", "range", "superRelation");
            assertThat(fields(validateEdit(cls))).containsExactly("broaderConcept");
            assertThat(fields(ConceptInputValidator.validate(prop))).containsExactly("domain", "superProperty");
        }

        @Test
        void anIriThatCouldBreakOutOfASparqlTokenIsRejected() {
            RelationshipConceptModel rel = ConceptModels.vztah("Pojem");
            rel.setConceptType("VZTAH");
            rel.setDomain(CLASS + "> ?p ?o } #");
            ClassConceptModel cls = createModel();
            cls.setExactMatch(List.of("urn:x"));

            assertThat(fields(ConceptInputValidator.validate(rel))).containsExactly("domain");
            assertThat(fields(ConceptInputValidator.validate(cls))).containsExactly("exactMatch");
        }

        @Test
        void blankReferencesClearAndAreNotErrors() {
            RelationshipConceptEditModel rel = new RelationshipConceptEditModel();
            rel.setConceptType("VZTAH");
            rel.setDomain(" ");
            rel.setRange("");
            rel.setSuperRelation(List.of());

            assertThat(validateEdit(rel)).isEmpty();
        }
    }

    @Nested
    class EliValidation {

        @Test
        void acceptsValidEliAcrossAllThreeFields() {
            ClassConceptModel m = createModel();
            m.setDefiningLegalSource(List.of(VALID_FRAGMENT));
            m.setRelatedLegalSource(List.of(VALID_LAW));
            m.setPrivacyProvisions(List.of(VALID_FRAGMENT));
            m.setIsPublic(false);

            assertThat(ConceptInputValidator.validate(m)).isEmpty();
        }

        @Test
        void acceptsLegacyHostThatCanonicalizes() {
            ClassConceptModel m = createModel();
            m.setDefiningLegalSource(List.of(LEGACY_HOST));

            assertThat(ConceptInputValidator.validate(m))
                    .as("legacy e-Sbírka host must canonicalize and be accepted")
                    .isEmpty();
        }

        @Test
        void acceptsEliOnAnyHostOrRelative() {
            String eliPart = "eli/cz/sb/2009/111/2026-01-01/dokument/norma/cast_1/hlava_1/par_1/pism_b";
            ClassConceptModel m = createModel();
            m.setDefiningLegalSource(List.of("https://e-sbirka.gov.cz/" + eliPart, "/" + eliPart));
            m.setRelatedLegalSource(List.of(eliPart));
            m.setPrivacyProvisions(List.of("https://www.e-sbirka.cz/" + eliPart));
            m.setIsPublic(false);

            assertThat(ConceptInputValidator.validate(m))
                    .as("the host is ignored and the ELI part taken, as in the spreadsheet conversion")
                    .isEmpty();
        }

        @Test
        void rejectsNonEsbirkaIriAndNamesFieldAndValue() {
            ClassConceptModel m = createModel();
            m.setDefiningLegalSource(List.of(BAD_ELI));

            List<InvalidInput> problems = ConceptInputValidator.validate(m);

            assertThat(problems).hasSize(1);
            assertThat(problems.get(0).field()).isEqualTo("definingLegalSource");
            assertThat(problems.get(0).value()).isEqualTo(BAD_ELI);
            assertThat(problems.get(0).reason()).isEqualTo(ConceptInputValidator.REASON_ELI);
        }

        @Test
        void rejectsCombinedEliValue() {
            ClassConceptModel m = createModel();
            m.setDefiningLegalSource(List.of(VALID_LAW + ";" + VALID_LAW));

            assertThat(fields(ConceptInputValidator.validate(m))).isEqualTo(List.of("definingLegalSource"));
        }

        @Test
        void nullAndBlankEntriesAreNotErrors() {
            ClassConceptModel m = createModel();
            m.setDefiningLegalSource(null);
            m.setRelatedLegalSource(Arrays.asList("   ", null));
            m.setPrivacyProvisions(List.of());

            assertThat(ConceptInputValidator.validate(m)).isEmpty();
        }
    }

    @Nested
    class GapsCreatePreviouslyMissed {

        @Test
        void rejectsPublicConceptCarryingPrivacyProvisions() {
            ClassConceptModel m = createModel();
            m.setIsPublic(true);
            m.setPrivacyProvisions(List.of(VALID_FRAGMENT));

            assertThat(fields(ConceptInputValidator.validate(m)))
                    .as("a concept cannot be public and carry non-public provisions")
                    .contains("isPublic");
        }

        @Test
        void rejectsOffAllowlistGovernanceValues() {
            ClassConceptModel m = createModel();
            m.setContentType("naprosto vymyšlený typ");

            assertThat(fields(ConceptInputValidator.validate(m)))
                    .as("off-allowlist governance values used to be minted into codelist IRIs")
                    .contains("governance");
        }

        @Test
        void acceptsAllowlistedGovernanceValues() {
            ClassConceptModel m = createModel();
            m.setContentType("provozní");
            m.setAcquisitionMethod("vlastní");
            m.setSharingMethod(List.of("veřejně přístupné"));

            assertThat(ConceptInputValidator.validate(m)).isEmpty();
        }

        @Test
        void acceptsEveryAllowlistedGovernanceValue() {
            List<String> sharing = List.of("veřejně přístupné", "poskytované na žádost",
                    "nesdílené", "zpřístupňované pro výkon agendy");
            List<String> acquisition = List.of("základních registrů", "jiných agend", "vlastní");
            List<String> content = List.of("provozní", "identifikační", "evidenční", "statistické");

            for (String s : sharing) {
                ClassConceptModel m = createModel();
                m.setSharingMethod(List.of(s));
                assertThat(ConceptInputValidator.validate(m)).as("sharing method rejected: " + s).isEmpty();
            }
            for (String a : acquisition) {
                ClassConceptModel m = createModel();
                m.setAcquisitionMethod(a);
                assertThat(ConceptInputValidator.validate(m)).as("acquisition method rejected: " + a).isEmpty();
            }
            for (String c : content) {
                ClassConceptModel m = createModel();
                m.setContentType(c);
                assertThat(ConceptInputValidator.validate(m)).as("content type rejected: " + c).isEmpty();
            }
        }

        @Test
        void rejectsMalformedAgendaAndAisCodes() {
            ClassConceptModel m = createModel();
            m.setAgendaCode("not-an-agenda");
            m.setAgendaSystemCode("not-an-ais");

            List<String> f = fields(ConceptInputValidator.validate(m));
            assertThat(f).contains("agendaCode");
            assertThat(f).contains("agendaSystemCode");
        }

        @Test
        void rejectsInvalidExactMatchIri() {
            ClassConceptModel m = createModel();
            m.setExactMatch(List.of("not-a-valid-iri"));

            assertThat(fields(ConceptInputValidator.validate(m))).isEqualTo(List.of("exactMatch"));
        }

        @Test
        void rejectsBlankNonLegalSourceUrl() {
            ClassConceptModel m = createModel();
            m.setDefiningNonLegalSource(List.of(doc("   ")));

            assertThat(fields(ConceptInputValidator.validate(m))).isEqualTo(List.of("definingNonLegalSource"));
        }
    }

    @Nested
    class CreateEditParity {

        @Test
        void sameBadEliRejectedOnBothVerbs() {
            ClassConceptModel c = createModel();
            c.setDefiningLegalSource(List.of(BAD_ELI));
            ClassConceptEditModel e = editModel();
            e.setDefiningLegalSource(List.of(BAD_ELI));

            assertThat(fields(ConceptInputValidator.validate(c))).isEqualTo(fields(validateEdit(e)));
        }

        @Test
        void samePrivacyConflictRejectedOnBothVerbs() {
            ClassConceptModel c = createModel();
            c.setIsPublic(true);
            c.setPrivacyProvisions(List.of(VALID_FRAGMENT));
            ClassConceptEditModel e = editModel();
            e.setIsPublic(true);
            e.setPrivacyProvisions(List.of(VALID_FRAGMENT));

            assertThat(fields(ConceptInputValidator.validate(c))).isEqualTo(fields(validateEdit(e)));
        }

        @Test
        void sameGovernanceViolationRejectedOnBothVerbs() {
            ClassConceptModel c = createModel();
            c.setAcquisitionMethod("vymyšlený způsob");
            ClassConceptEditModel e = editModel();
            e.setAcquisitionMethod("vymyšlený způsob");

            assertThat(fields(ConceptInputValidator.validate(c))).isEqualTo(fields(validateEdit(e)));
        }

        @Test
        void sameValidPayloadAcceptedOnBothVerbs() {
            ClassConceptModel c = createModel();
            c.setDefiningLegalSource(List.of(VALID_LAW));
            c.setContentType("provozní");
            ClassConceptEditModel e = editModel();
            e.setDefiningLegalSource(List.of(VALID_LAW));
            e.setContentType("provozní");

            assertThat(ConceptInputValidator.validate(c)).isEmpty();
            assertThat(validateEdit(e)).isEmpty();
        }
    }

    @Nested
    class AllConceptTypes {

        @Test
        void validatesPrivacyProvisionsOnPropertyConcept() {
            PropertyConceptModel m = ConceptModels.vlastnost("Pojem");
            m.setConceptType("VLASTNOST");
            m.setPrivacyProvisions(List.of(BAD_ELI));

            assertThat(fields(ConceptInputValidator.validate(m))).isEqualTo(List.of("privacyProvisions"));
        }

        @Test
        void validatesPrivacyProvisionsOnRelationshipConcept() {
            RelationshipConceptModel m = ConceptModels.vztah("Pojem");
            m.setConceptType("VZTAH");
            m.setPrivacyProvisions(List.of(BAD_ELI));

            assertThat(fields(ConceptInputValidator.validate(m))).isEqualTo(List.of("privacyProvisions"));
        }

        @Test
        void codeListRulesAreClassOnly() {
            // Property/relationship views carry null code-list fields, so the rules are no-ops.
            PropertyConceptModel p = ConceptModels.vlastnost("Pojem");
            p.setConceptType("VLASTNOST");

            assertThat(ConceptInputValidator.validate(p)).isEmpty();
        }

        @Test
        void rejectsIncompleteCodeListOnClass() {
            ClassConceptModel m = createModel();
            m.setCodeListIri("https://data.gov.cz/zdroj/číselník/x");

            assertThat(fields(ConceptInputValidator.validate(m)))
                    .as("code-list IRI and dataset are mandatory together")
                    .contains("codeListIri");
        }
    }

    @Nested
    class Aggregation {

        @Test
        void collectsEveryOffenderRatherThanFailingFast() {
            ClassConceptModel m = createModel();
            m.setDefiningLegalSource(List.of(BAD_ELI, VALID_FRAGMENT));
            m.setRelatedLegalSource(List.of(BAD_ELI));
            m.setPrivacyProvisions(List.of(BAD_ELI));
            m.setExactMatch(List.of("not-a-valid-iri"));
            m.setAgendaCode("bogus");

            List<InvalidInput> problems = ConceptInputValidator.validate(m);

            assertThat(problems).as("expected every offender, got: " + problems).hasSizeGreaterThanOrEqualTo(5);
            List<String> f = fields(problems);
            assertThat(f).contains("definingLegalSource");
            assertThat(f).contains("relatedLegalSource");
            assertThat(f).contains("privacyProvisions");
            assertThat(f).contains("exactMatch");
            assertThat(f).contains("agendaCode");
        }

        @Test
        void theMessageNamesTheConceptAndEveryProblem() {
            ClassConceptModel m = ConceptModels.trida("Auto");
            m.setDescriptionModel(Texts.description("en", "Car"));
            m.setAgendaCode("bogus");

            assertThatThrownBy(() -> ConceptInputValidator.requireValid(m))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessage("Neplatné hodnoty při vytváření pojmu „Auto“: Popis pojmu musí obsahovat českou"
                            + " variantu (cs).; agendaCode='bogus' (neplatný kód agendy)");
        }

        @Test
        void aMissingPayloadIsRejected() {
            assertThatThrownBy(() -> ConceptInputValidator.requireValid((ClassConceptModel) null))
                    .isInstanceOf(OntologyInputException.class);
        }
    }

    /** The payload type selects the editor, so a wrong one would write another type's fields onto the concept. */
    @Nested
    class StoredType {

        private static Resource stored(Resource... kinds) {
            Resource concept = ModelFactory.createDefaultModel().createResource("https://slovník.gov.cz/test/pojem/a");
            concept.addProperty(RDF.type, SKOS.Concept);
            for (Resource kind : kinds) concept.addProperty(RDF.type, kind);
            return concept;
        }

        private static final Map<Resource, ConceptEditModel> MODEL_OF_KIND = Map.of(
                OWL2.Class, EditModels.trida(),
                OWL2.DatatypeProperty, EditModels.vlastnost(),
                OWL2.ObjectProperty, EditModels.vztah());

        @Test
        void onlyTheStoredTypeIsAccepted() {
            MODEL_OF_KIND.forEach((storedKind, matching) -> MODEL_OF_KIND.forEach((kind, payload) -> {
                List<String> problems = fields(ConceptInputValidator.validate(payload, stored(storedKind)));
                if (kind.equals(storedKind)) {
                    assertThat(problems).isEmpty();
                } else {
                    assertThat(problems).as(payload.getConceptType() + " on " + storedKind).containsExactly("conceptType");
                }
            }));
        }

        @Test
        void theMessageNamesBothTypes() {
            assertThat(ConceptInputValidator.validate(EditModels.trida(), stored(OWL2.ObjectProperty)).get(0).toString())
                    .isEqualTo("conceptType='TRIDA' (typ pojmu nelze změnit, uložený typ je VZTAH)");
        }

        @Test
        void theTypeProblemIsReportedTogetherWithTheOthers() {
            ClassConceptEditModel m = editModel();
            m.setAgendaCode("bogus");

            assertThat(fields(ConceptInputValidator.validate(m, stored(OWL2.DatatypeProperty))))
                    .containsExactly("conceptType", "agendaCode");
        }

        @Test
        void noKindOrSeveralKindsAreLeftToTheWriteGate() {
            assertThat(ConceptInputValidator.validate(editModel(), stored())).isEmpty();
            assertThat(ConceptInputValidator.validate(editModel(),
                    stored(OWL2.DatatypeProperty, OWL2.ObjectProperty))).isEmpty();
        }
    }

    /** Labels are judged as they will be stored, not as the payload carries them. */
    @Nested
    class EditedLabels {

        private static Resource stored(String... nameLangs) {
            Resource concept = ModelFactory.createDefaultModel().createResource("https://slovník.gov.cz/test/pojem/a");
            for (String lang : nameLangs) {
                concept.addProperty(SKOS.prefLabel, "název", lang);
                concept.addProperty(DCTerms.description, "popis", lang);
                concept.addProperty(SKOS.definition, "definice", lang);
            }
            return concept;
        }

        private static List<String> problems(Resource stored, Map<String, String> name, Map<String, String> text) {
            return fields(ConceptInputValidator.validate(EditModels.trida(m -> {
                if (name != null) m.setNameModel(Texts.name(name));
                if (text != null) {
                    m.setDescriptionModel(Texts.description(text));
                    m.setDefinitionModel(Texts.definition(text));
                }
            }), stored));
        }

        @Test
        void removingCzechIsRejected() {
            assertThat(problems(stored("cs", "en"), Map.of("cs", " "), Map.of("cs", "")))
                    .containsExactly("nameModel", "descriptionModel", "definitionModel");
        }

        @Test
        void removingTheOnlyNameIsRejectedButClearingATextIsNot() {
            assertThat(problems(stored("cs"), Map.of("cs", ""), Map.of("cs", ""))).containsExactly("nameModel");
        }

        @Test
        void anEnglishOnlyTextIsRejectedWhereNothingCzechIsStored() {
            assertThat(problems(stored(), null, Map.of("en", "text")))
                    .containsExactly("descriptionModel", "definitionModel");
        }

        @Test
        void anEnglishOnlyPayloadIsAcceptedWhereCzechIsStored() {
            assertThat(problems(stored("cs"), Map.of("en", "name"), Map.of("en", "text"))).isEmpty();
        }

        @Test
        void storedLabelsWithoutCzechNeedCzechOnTheNextEditThatCarriesThem() {
            assertThat(problems(stored("en"), Map.of("en", "název"), Map.of("en", "text")))
                    .containsExactly("nameModel", "descriptionModel", "definitionModel");
            assertThat(problems(stored("en"), Map.of("cs", "nový"), Map.of("cs", "nový"))).isEmpty();
            assertThat(problems(stored("en"), null, null)).isEmpty();
        }

        @Test
        void aBlankLanguageTagCountsAsCzechBecauseItIsStoredAsCzech() {
            assertThat(problems(stored("en"), Map.of("", "název"), Map.of(" ", "text"))).isEmpty();
        }

        @Test
        void anEmptyMapLeavesTheNameAndClearsTheTexts() {
            assertThat(problems(stored("cs", "en"), Map.of(), Map.of())).isEmpty();
        }
    }

    @Nested
    class DataType {

        @ParameterizedTest
        @ValueSource(strings = {"to není typ", "xsd:decimal", "https://example.org/typ"})
        void anUnknownDataTypeIsRejectedOnBothVerbs(String dataType) {
            assertThat(fields(ConceptInputValidator.validate(
                    ConceptModels.vlastnost("V", m -> m.setDataType(dataType))))).containsExactly("dataType");
            assertThat(fields(validateEdit(EditModels.vlastnost(m -> m.setDataType(dataType)))))
                    .containsExactly("dataType");
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {" ", "double", "xsd:string", "http://www.w3.org/2001/XMLSchema#date", "Datum"})
        void aKnownOrBlankDataTypeIsAccepted(String dataType) {
            assertThat(ConceptInputValidator.validate(
                    ConceptModels.vlastnost("V", m -> m.setDataType(dataType)))).isEmpty();
            assertThat(validateEdit(EditModels.vlastnost(m -> m.setDataType(dataType)))).isEmpty();
        }
    }

    @Nested
    class CodeListsOfOneRequest {

        private static ClassConceptModel withCodeList(String graph, String iri, String dataset) {
            return ConceptModels.trida("T", m -> {
                m.setOntologyGraphName(graph);
                m.setCodeListIri(iri);
                m.setCodeListDataset(dataset);
            });
        }

        @Test
        void oneCodeListWithTwoDatasetsIsRejected() {
            assertThatThrownBy(() -> ConceptInputValidator.requireOneDatasetPerCodeList(List.of(
                    withCodeList("g", "https://a.cz/c", "https://data.gov.cz/zdroj/datové-sady/1"),
                    withCodeList("g", " https://a.cz/c ", "https://data.gov.cz/zdroj/datové-sady/2"))))
                    .isInstanceOf(ConceptValidationException.class)
                    .hasMessageContaining("https://a.cz/c má v požadavku více datových sad");
        }

        @Test
        void theSameDatasetOtherVocabulariesAndConceptsWithoutACodeListAreAccepted() {
            assertThatCode(() -> ConceptInputValidator.requireOneDatasetPerCodeList(List.of(
                    withCodeList("g", "https://a.cz/c", "https://data.gov.cz/zdroj/datové-sady/1"),
                    withCodeList("g", "https://a.cz/c", "https://data.gov.cz/zdroj/datov%C3%A9-sady/1"),
                    withCodeList("h", "https://a.cz/c", "https://data.gov.cz/zdroj/datové-sady/2"),
                    withCodeList("g", null, null), withCodeList("g", "https://a.cz/c", " "),
                    ConceptModels.vztah("V")))).doesNotThrowAnyException();
        }
    }

    @Test
    void invalidInputWithoutAValuePrintsOnlyItsReason() {
        assertThat(new InvalidInput("isPublic", null, "Třída nemůže být současně veřejná").toString())
                .isEqualTo("Třída nemůže být současně veřejná");
        assertThat(new InvalidInput("exactMatch", "x", "neplatné IRI").toString())
                .isEqualTo("exactMatch='x' (neplatné IRI)");
    }

    @org.junit.jupiter.api.Nested
    class KnownReferences {

        private static final String VOCABULARY = "https://slovník.gov.cz/test";
        private static final String OWN = VOCABULARY + "/pojem/a";
        private static final String OTHER_OWN = VOCABULARY + "/pojem/b";
        private static final String FOREIGN = "https://slovník.gov.cz/jiný/pojem/a";

        private final java.util.List<java.util.Collection<String>> asked = new java.util.ArrayList<>();

        private ConceptInputValidator.VocabularyConcepts holding(String... existing) {
            return iris -> {
                asked.add(iris);
                return java.util.Arrays.stream(existing).filter(iris::contains).collect(java.util.stream.Collectors.toSet());
            };
        }

        private ConceptInputView vztah(String domain, String range, String... exactMatch) {
            com.dia.ismdtoolbackend.models.concept.RelationshipConceptModel m =
                    new com.dia.ismdtoolbackend.models.concept.RelationshipConceptModel();
            m.setConceptType("vztah");
            m.setDomain(domain);
            m.setRange(range);
            m.setExactMatch(java.util.List.of(exactMatch));
            return ConceptInputView.of(m);
        }

        @Test
        void anUnknownOwnReference_isNamedWithItsField() {
            assertThat(ConceptInputValidator.unknownReferences(java.util.List.of(vztah(OWN, OTHER_OWN)), Set.of(),
                    VOCABULARY, holding(OWN)))
                    .containsExactly(new ConceptInputValidator.InvalidInput("range", OTHER_OWN,
                            ConceptInputValidator.REASON_UNKNOWN_CONCEPT));
        }

        @Test
        void exactMatchIsAReferenceToo() {
            assertThat(ConceptInputValidator.unknownReferences(java.util.List.of(vztah(null, null, OWN)), Set.of(),
                    VOCABULARY, holding()))
                    .extracting(ConceptInputValidator.InvalidInput::field).containsExactly("exactMatch");
        }

        @Test
        void foreignReferences_areNotLookedUp() {
            assertThat(ConceptInputValidator.unknownReferences(java.util.List.of(vztah(FOREIGN, FOREIGN)), Set.of(),
                    VOCABULARY, holding())).isEmpty();
            assertThat(asked).as("nothing own to ask about").isEmpty();
        }

        @Test
        void referencesTheStoredConceptHolds_areNotJudged() {
            assertThat(ConceptInputValidator.unknownReferences(java.util.List.of(vztah(OWN, OTHER_OWN)),
                    Set.of(OWN, OTHER_OWN), VOCABULARY, holding())).isEmpty();
            assertThat(asked).isEmpty();
        }

        @Test
        void theWholeRequestIsAskedAboutOnce() {
            ConceptInputValidator.unknownReferences(java.util.List.of(vztah(OWN, OTHER_OWN), vztah(OTHER_OWN, OWN)),
                    Set.of(), VOCABULARY, holding(OWN, OTHER_OWN));

            assertThat(asked).singleElement().satisfies(iris -> assertThat(iris).containsExactlyInAnyOrder(OWN, OTHER_OWN));
        }

        @Test
        void requireKnownReferences_refusesWithTheConceptValidationError() {
            assertThatThrownBy(() -> ConceptInputValidator.requireKnownReferences(java.util.List.of(vztah(OWN, OWN)),
                    Set.of(), VOCABULARY, holding()))
                    .isInstanceOf(com.dia.ismdtoolbackend.exception.ConceptValidationException.class)
                    .hasMessageStartingWith("Neplatné odkazy na pojmy: ")
                    .hasMessageContaining("domain='" + OWN + "'");
        }
    }
}
