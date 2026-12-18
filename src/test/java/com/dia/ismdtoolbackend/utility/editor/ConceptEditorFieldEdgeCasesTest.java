package com.dia.ismdtoolbackend.utility.editor;

import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import com.dia.ismdtoolbackend.testsupport.rdf.Ttl;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.PropertyConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.RelationshipConceptEditModel;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import org.apache.jena.vocabulary.OWL2;

import static com.dia.ismdtoolbackend.constants.VocabularyConstants.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Granular branch coverage for the per-field updaters in ConceptFieldUpdaters,
 * exercised through ConceptEditor with real edit models. Focus: the
 * "clear-when-empty", "no-op-when-unchanged", "URI vs literal", and rdf:type
 * transition branches that the higher-level tests don't all hit.
 * <p>
 * Edits keep the prefLabel unchanged so no IRI rename occurs — the concept is
 * read back from its original IRI.
 */
class ConceptEditorFieldEdgeCasesTest {

    private ConceptEditor editor;
    private Model model;

    @BeforeEach
    void setUp() {
        editor = new ConceptEditor();
        model = ModelFactory.createDefaultModel();
    }

    private ClassConceptEditModel classModel() {
        ClassConceptEditModel m = new ClassConceptEditModel();
        m.setConceptType("TRIDA");
        return m;
    }

    private PropertyConceptEditModel propertyModel() {
        PropertyConceptEditModel m = new PropertyConceptEditModel();
        m.setConceptType("VLASTNOST");
        return m;
    }

    private RelationshipConceptEditModel relationshipModel() {
        RelationshipConceptEditModel m = new RelationshipConceptEditModel();
        m.setConceptType("VZTAH");
        return m;
    }

    private Resource seedClass(String iri) {
        Resource r = model.createResource(iri);
        r.addProperty(SKOS.prefLabel, model.createLiteral("Třída", "cs"));
        r.addProperty(RDF.type, OWL2.Class);
        return r;
    }

    private Resource seedProperty(String iri) {
        Resource r = model.createResource(iri);
        r.addProperty(SKOS.prefLabel, model.createLiteral("Vlastnost", "cs"));
        r.addProperty(RDF.type, OWL2.DatatypeProperty);
        return r;
    }

    // ---- updateClassType: rdf:type subjekt/objekt transitions ----

    @Test
    void classType_addsTSP_whenNewlySubjekt() {
        String iri = DEFAULT_NS + "ct-add-tsp";
        seedClass(iri);
        ClassConceptEditModel m = classModel();
        m.setType("Typ subjektu práva");

        editor.editConcept(iri, m, model, null);

        assertThat(model.getResource(iri).hasProperty(RDF.type, model.getResource(OfnIris.TYP_SUBJEKTU_PRAVA))).isTrue();
    }

    @Test
    void classType_removesTSP_whenNoLongerSubjekt() {
        String iri = DEFAULT_NS + "ct-remove-tsp";
        Resource r = seedClass(iri);
        r.addProperty(RDF.type, model.getResource(OfnIris.TYP_SUBJEKTU_PRAVA));
        ClassConceptEditModel m = classModel();
        m.setType("Typ objektu práva");   // objekt, not subjekt

        editor.editConcept(iri, m, model, null);

        Resource updated = model.getResource(iri);
        assertThat(updated.hasProperty(RDF.type, model.getResource(OfnIris.TYP_SUBJEKTU_PRAVA)))
                .as("TSP should be removed when no longer subjekt")
                .isFalse();
        assertThat(updated.hasProperty(RDF.type, model.getResource(OfnIris.TYP_OBJEKTU_PRAVA)))
                .as("TOP should be added for objekt")
                .isTrue();
    }

    @Test
    void classType_noChange_whenStillSubjekt() {
        String iri = DEFAULT_NS + "ct-noop";
        Resource r = seedClass(iri);
        r.addProperty(RDF.type, model.getResource(OfnIris.TYP_SUBJEKTU_PRAVA));
        ClassConceptEditModel m = classModel();
        m.setType("Typ subjektu práva");   // still subjekt

        editor.editConcept(iri, m, model, null);

        assertThat(model.getResource(iri).hasProperty(RDF.type, model.getResource(OfnIris.TYP_SUBJEKTU_PRAVA))).isTrue();
    }

    @Test
    void classType_nullType_isNoOp() {
        String iri = DEFAULT_NS + "ct-null";
        seedClass(iri);
        long before = model.size();
        ClassConceptEditModel m = classModel();
        m.setType(null);

        editor.editConcept(iri, m, model, null);
        assertThat(model.size()).isEqualTo(before);
    }

    // ---- updateDomainRange: clear / no-op / URI passthrough ----

    @Test
    void domain_clearedWhenBlank() {
        String iri = DEFAULT_NS + "dom-clear";
        Resource r = seedProperty(iri);
        r.addProperty(RDFS.domain, model.createResource(DEFAULT_NS + "old-domain"));
        PropertyConceptEditModel m = propertyModel();
        m.setDomain("");   // blank → clear

        editor.editConcept(iri, m, model, null);
        assertThat(model.getResource(iri).hasProperty(RDFS.domain)).isFalse();
    }

    @Test
    void domain_noOpWhenUnchanged() {
        String iri = DEFAULT_NS + "dom-noop";
        String domainIri = "https://example.org/Osoba";
        Resource r = seedProperty(iri);
        r.addProperty(RDFS.domain, model.createResource(domainIri));
        long before = model.size();
        PropertyConceptEditModel m = propertyModel();
        m.setDomain(domainIri);   // same URI

        editor.editConcept(iri, m, model, null);
        assertThat(model.size()).as("unchanged domain must not restage").isEqualTo(before);
    }

    @Test
    void domain_blankWithNoExisting_isNoOp() {
        String iri = DEFAULT_NS + "dom-blank-none";
        seedProperty(iri);
        long before = model.size();
        PropertyConceptEditModel m = propertyModel();
        m.setDomain("   ");

        editor.editConcept(iri, m, model, null);
        assertThat(model.size()).isEqualTo(before);
    }

    // ---- updateDataTypeRange: clear / change ----

    @Test
    void dataType_blankBecomesLiteral() {
        String iri = DEFAULT_NS + "dt-clear";
        Resource r = seedProperty(iri);
        r.addProperty(RDFS.range, model.createResource("http://www.w3.org/2001/XMLSchema#string"));
        PropertyConceptEditModel m = propertyModel();
        m.setDataType("");

        editor.editConcept(iri, m, model, null);
        assertThat(Ttl.iris(model, iri, RDFS.range)).containsExactly(RDFS.Literal.getURI());
    }

    // ---- updateBroaderConceptList: clear when emptied ----

    @Test
    void broaderConcept_clearedWhenEmptyList() {
        String iri = DEFAULT_NS + "broader-clear";
        Resource r = seedClass(iri);
        r.addProperty(RDFS.subClassOf, model.createResource(DEFAULT_NS + "parent"));
        ClassConceptEditModel m = classModel();
        m.setBroaderConcept(List.of());   // empty → clear

        editor.editConcept(iri, m, model, null);
        assertThat(model.getResource(iri).hasProperty(RDFS.subClassOf)).isFalse();
    }

    @Test
    void broaderConcept_noOpWhenUnchanged() {
        String iri = DEFAULT_NS + "broader-noop";
        String parent = "https://example.org/Parent";
        Resource r = seedClass(iri);
        r.addProperty(RDFS.subClassOf, model.createResource(parent));
        ClassConceptEditModel m = classModel();
        m.setBroaderConcept(List.of(parent));

        long before = model.size();
        editor.editConcept(iri, m, model, null);
        assertThat(model.size()).isEqualTo(before);
    }

    // ---- updateAgenda / updateAIS: blank clears ----

    @Test
    void agenda_blankClearsExisting() {
        String iri = DEFAULT_NS + "agenda-clear";
        Resource r = seedClass(iri);
        Property agendaProp = model.createProperty(DEFAULT_NS + AGENDOVY_104 + AGENDA_LONG);
        r.addProperty(agendaProp, model.createLiteral("A123"));
        ClassConceptEditModel m = classModel();
        m.setAgendaCode("");

        editor.editConcept(iri, m, model, null);
        assertThat(model.getResource(iri).hasProperty(agendaProp)).isFalse();
    }

    // ---- updateAgenda / updateAIS: valid value writes the property ----

    @Test
    void agenda_validValueIsWritten() {
        String iri = DEFAULT_NS + "agenda-valid";
        seedClass(iri);
        Property agendaProp = model.createProperty(DEFAULT_NS + AGENDOVY_104 + AGENDA_LONG);
        ClassConceptEditModel m = classModel();
        m.setAgendaCode("A123");   // canonical agenda code

        editor.editConcept(iri, m, model, null);

        assertThat(model.getResource(iri).hasProperty(agendaProp)).as("a valid agenda code must be written").isTrue();
    }

    @Test
    void ais_validValueIsWritten() {
        String iri = DEFAULT_NS + "ais-valid";
        seedClass(iri);
        Property aisProp = model.createProperty(DEFAULT_NS + AGENDOVY_104 + UDAJE_AIS);
        ClassConceptEditModel m = classModel();
        m.setAgendaSystemCode("5378");   // AIS codes are numeric (^\d+$)

        editor.editConcept(iri, m, model, null);

        assertThat(model.getResource(iri).hasProperty(aisProp)).as("a valid AIS code must be written").isTrue();
    }

    // ---- updateCodeListDataset: create / clear blank-node structure ----

    @Test
    void codeListDataset_createsBlankNodeStructure_whenSet() {
        String iri = DEFAULT_NS + "codelist-create";
        seedClass(iri);
        Property instanceDefinedBy = model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM);
        ClassConceptEditModel m = classModel();
        m.setCodeListIri("https://data.mvcr.gov.cz/zdroj/číselníky/ciselnik-1");
        m.setCodeListDataset("https://data.gov.cz/zdroj/datové-sady/ciselnik-1");

        editor.editConcept(iri, m, model, null);

        Resource updated = model.getResource(iri);
        assertThat(updated.hasProperty(instanceDefinedBy)).as("code-list link must be created").isTrue();
        Resource blankNode = updated.getProperty(instanceDefinedBy).getObject().asResource();
        Property datasetProp = model.createProperty(OFN_NAMESPACE_LEGAL + MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU);
        assertThat(blankNode.hasProperty(datasetProp)).as("blank node must carry the dataset URL").isTrue();
        assertThat(blankNode.hasProperty(RDF.type, model.getResource(OFN_NAMESPACE_LEGAL + CISELNIK)))
                .as("blank node must be typed as číselník")
                .isTrue();
    }

    @Test
    void codeListDataset_removesExistingStructure_whenBlank() {
        String iri = DEFAULT_NS + "codelist-clear";
        Resource r = seedClass(iri);
        // seed an existing code-list blank-node structure
        Property instanceDefinedBy = model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM);
        Property datasetProp = model.createProperty(OFN_NAMESPACE_LEGAL + MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU);
        Resource bn = model.createResource();
        bn.addProperty(RDF.type, model.getResource(OFN_NAMESPACE_LEGAL + CISELNIK));
        bn.addProperty(datasetProp, model.createResource("https://data.gov.cz/dataset/old"));
        r.addProperty(instanceDefinedBy, bn);

        ClassConceptEditModel m = classModel();
        m.setCodeListDataset("");   // blank → remove structure

        editor.editConcept(iri, m, model, null);

        assertThat(model.getResource(iri).hasProperty(instanceDefinedBy))
                .as("code-list link must be removed")
                .isFalse();
        assertThat(bn.hasProperty(datasetProp)).as("blank node statements must be removed").isFalse();
    }

    @Test
    void codeListDataset_nullIsNoOp() {
        String iri = DEFAULT_NS + "codelist-null";
        seedClass(iri);
        long before = model.size();
        ClassConceptEditModel m = classModel();
        m.setCodeListDataset(null);

        editor.editConcept(iri, m, model, null);
        assertThat(model.size()).isEqualTo(before);
    }

    // ---- named číselník: rewrite must leave no stale subject behind ----

    @Test
    void codeList_namedCiselnik_leavesNoStaleTriples_whenIriChanges() {
        String iri = DEFAULT_NS + "codelist-swap";
        Resource r = seedClass(iri);
        String oldCodeList = "https://data.mvcr.gov.cz/zdroj/číselníky/stary";
        String newCodeList = "https://data.mvcr.gov.cz/zdroj/číselníky/novy";

        Property instanceDefinedBy = model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM);
        Property datasetProp = model.createProperty(OFN_NAMESPACE_LEGAL + MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU);
        Resource oldNode = model.createResource(oldCodeList);
        oldNode.addProperty(RDF.type, model.getResource(OFN_NAMESPACE_LEGAL + CISELNIK));
        oldNode.addProperty(datasetProp, model.createResource("https://data.gov.cz/zdroj/datové-sady/stara"));
        r.addProperty(instanceDefinedBy, oldNode);

        ClassConceptEditModel m = classModel();
        m.setCodeListIri(newCodeList);
        m.setCodeListDataset("https://data.gov.cz/zdroj/datové-sady/nova");

        editor.editConcept(iri, m, model, null);

        // The old číselník carries no skos:inScheme, so a leaked subject would be invisible
        // to the reconciler and could never be repaired — it must be gone entirely.
        assertThat(model.containsResource(model.createResource(oldCodeList)))
                .as("old číselník subject must leave no triples behind")
                .isFalse();

        Resource updated = model.getResource(iri);
        Resource linked = updated.getProperty(instanceDefinedBy).getObject().asResource();
        assertThat(linked.getURI()).as("concept must link to the new číselník").isEqualTo(newCodeList);
        assertThat(linked.hasProperty(datasetProp)).as("new číselník must carry its dataset").isTrue();
    }

    // ---- the FE's codelist actions: "" / "" deletes, null / null keeps ----

    private Resource seedNamedCodeList(Resource concept, String codeListIri, String datasetIri) {
        Resource node = model.createResource(codeListIri);
        node.addProperty(RDF.type, model.getResource(OFN_NAMESPACE_LEGAL + CISELNIK));
        node.addProperty(model.createProperty(OFN_NAMESPACE_LEGAL + MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU),
                model.createResource(datasetIri));
        concept.addProperty(model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM), node);
        return node;
    }

    @Test
    void codeList_bothBlank_deletesTheLinkAndTheCiselnikNode() {
        String iri = DEFAULT_NS + "codelist-delete";
        String codeList = "https://rpp-opendata.egon.gov.cz/odrpp/zdroj/číselníky/151/2024-01-01";
        seedNamedCodeList(seedClass(iri), codeList, "https://data.gov.cz/zdroj/datové-sady/17651921/5ccc4289");

        ClassConceptEditModel m = classModel();
        m.setCodeListIri("");
        m.setCodeListDataset("");

        editor.editConcept(iri, m, model, null);

        Property instanceDefinedBy = model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM);
        assertThat(model.getResource(iri).hasProperty(instanceDefinedBy))
                .as("code-list link must be removed")
                .isFalse();
        assertThat(model.containsResource(model.createResource(codeList)))
                .as("číselník subject must leave no triples behind")
                .isFalse();
    }

    @Test
    void codeList_bothNull_keepsTheStoredCodeList() {
        String iri = DEFAULT_NS + "codelist-keep";
        String codeList = "https://rpp-opendata.egon.gov.cz/odrpp/zdroj/číselníky/151/2024-01-01";
        String dataset = "https://data.gov.cz/zdroj/datové-sady/17651921/5ccc4289";
        seedNamedCodeList(seedClass(iri), codeList, dataset);

        editor.editConcept(iri, classModel(), model, null);

        Property instanceDefinedBy = model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM);
        Property datasetProp = model.createProperty(OFN_NAMESPACE_LEGAL + MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU);
        Resource linked = model.getResource(iri).getProperty(instanceDefinedBy).getObject().asResource();
        assertThat(linked.getURI()).as("stored číselník must stay linked").isEqualTo(codeList);
        assertThat(linked.getProperty(datasetProp).getObject().asResource().getURI()).isEqualTo(dataset);
        assertThat(linked.hasProperty(RDF.type, model.getResource(OFN_NAMESPACE_LEGAL + CISELNIK))).isTrue();
    }

    @Test
    void codeList_percentEncodedDataset_isAcceptedAndStoredAsRawUtf8() {
        String iri = DEFAULT_NS + "codelist-encoded";
        seedClass(iri);
        ClassConceptEditModel m = classModel();
        m.setCodeListIri("https://data.mvcr.gov.cz/zdroj/číselníky/ciselnik-1");
        m.setCodeListDataset("https://data.gov.cz/zdroj/datov%C3%A9-sady/17651921/5ccc4289");

        editor.editConcept(iri, m, model, null);

        Property instanceDefinedBy = model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM);
        Property datasetProp = model.createProperty(OFN_NAMESPACE_LEGAL + MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU);
        Resource linked = model.getResource(iri).getProperty(instanceDefinedBy).getObject().asResource();
        assertThat(linked.getProperty(datasetProp).getObject().asResource().getURI())
                .isEqualTo("https://data.gov.cz/zdroj/datové-sady/17651921/5ccc4289");
    }

    // ---- a číselník shared by several classes of the vocabulary ----

    private static final String SHARED = "https://data.mvcr.gov.cz/zdroj/číselníky/sdílený";
    private static final String SHARED_DATASET = "https://data.gov.cz/zdroj/datové-sady/sdílená";

    /** Two classes linked to one číselník; returns the číselník. */
    private Resource seedSharedCodeList(String iri, String otherIri) {
        seedNamedCodeList(seedClass(iri), SHARED, SHARED_DATASET);
        return seedNamedCodeList(seedClass(otherIri), SHARED, SHARED_DATASET);
    }

    private ClassConceptEditModel codeListEdit(String codeListIri, String dataset) {
        ClassConceptEditModel m = classModel();
        m.setCodeListIri(codeListIri);
        m.setCodeListDataset(dataset);
        return m;
    }

    private void assertCodeListIntact(Resource codeList, String dataset) {
        assertThat(codeList.hasProperty(RDF.type, model.getResource(OFN_NAMESPACE_LEGAL + CISELNIK))).isTrue();
        assertThat(codeList.listProperties(model.createProperty(OFN_NAMESPACE_LEGAL + MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU))
                .mapWith(st -> st.getResource().getURI()).toList()).containsExactly(dataset);
    }

    @Test
    void sharedCodeList_clearingItOnOneClassKeepsItForTheOther() {
        String iri = DEFAULT_NS + "shared-clear";
        String other = DEFAULT_NS + "shared-clear-other";
        Resource codeList = seedSharedCodeList(iri, other);

        editor.editConcept(iri, codeListEdit("", ""), model, null);

        Property link = model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM);
        assertThat(model.getResource(iri).hasProperty(link)).isFalse();
        assertThat(model.getResource(other).hasProperty(link, codeList)).isTrue();
        assertCodeListIntact(codeList, SHARED_DATASET);
    }

    @Test
    void sharedCodeList_switchingOneClassAwayKeepsItForTheOther() {
        String iri = DEFAULT_NS + "shared-switch";
        Resource codeList = seedSharedCodeList(iri, DEFAULT_NS + "shared-switch-other");

        editor.editConcept(iri, codeListEdit("https://data.mvcr.gov.cz/zdroj/číselníky/novy",
                "https://data.gov.cz/zdroj/datové-sady/nova"), model, null);

        assertCodeListIntact(codeList, SHARED_DATASET);
    }

    @Test
    void sharedCodeList_clearingItTogetherWithARenameKeepsItForTheOther() {
        String iri = DEFAULT_NS + "shared-rename";
        Resource codeList = seedSharedCodeList(iri, DEFAULT_NS + "shared-rename-other");
        ClassConceptEditModel m = codeListEdit("", "");
        m.setNameModel(Texts.name("cs", "Přejmenovaná třída"));

        String renamed = editor.editConcept(iri, m, model, null).newConceptIRI;

        assertThat(renamed).isNotEqualTo(iri);
        assertThat(model.getResource(renamed).hasProperty(
                model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM))).isFalse();
        assertCodeListIntact(codeList, SHARED_DATASET);
    }

    @Test
    void sharedCodeList_isRemovedWithItsLastLink() {
        String iri = DEFAULT_NS + "shared-last";
        String other = DEFAULT_NS + "shared-last-other";
        Resource codeList = seedSharedCodeList(iri, other);

        editor.editConcept(iri, codeListEdit("", ""), model, null);
        editor.editConcept(other, codeListEdit("", ""), model, null);

        assertThat(model.containsResource(codeList)).isFalse();
    }

    @Test
    void sharedCodeList_aNewDatasetReplacesTheOldOne() {
        String iri = DEFAULT_NS + "shared-dataset";
        Resource codeList = seedSharedCodeList(iri, DEFAULT_NS + "shared-dataset-other");

        editor.editConcept(iri, codeListEdit(SHARED, "https://data.gov.cz/zdroj/datové-sady/nova"), model, null);

        assertCodeListIntact(codeList, "https://data.gov.cz/zdroj/datové-sady/nova");
    }

    @Test
    void sharedCodeList_joiningItWithANewDatasetReplacesTheOldOne() {
        String iri = DEFAULT_NS + "shared-join";
        seedClass(iri);
        Resource codeList = seedNamedCodeList(seedClass(DEFAULT_NS + "shared-join-other"), SHARED, SHARED_DATASET);

        editor.editConcept(iri, codeListEdit(SHARED, "https://data.gov.cz/zdroj/datové-sady/nova"), model, null);

        assertCodeListIntact(codeList, "https://data.gov.cz/zdroj/datové-sady/nova");
    }

    @Test
    void codeList_savingItUnchangedStagesNothing() {
        String iri = DEFAULT_NS + "codelist-unchanged";
        seedNamedCodeList(seedClass(iri), SHARED, SHARED_DATASET);

        ConceptEditor.EditResult result = editor.editConcept(iri, codeListEdit(SHARED, SHARED_DATASET), model, null);

        assertThat(result.statementsToAdd).isEmpty();
        assertThat(result.statementsToRemove).isEmpty();
    }

    /** The last other link may be deleted before this edit reaches the store, and the číselník with it. */
    @Test
    void sharedCodeList_joiningItStagesAllItsStatements() {
        String iri = DEFAULT_NS + "shared-join-full";
        seedClass(iri);
        seedNamedCodeList(seedClass(DEFAULT_NS + "shared-join-full-other"), SHARED, SHARED_DATASET);

        ConceptEditor.EditResult result = editor.editConcept(iri, codeListEdit(SHARED, SHARED_DATASET), model, null);

        assertThat(result.statementsToAdd).hasSize(3);
        assertThat(result.statementsToRemove).isEmpty();
    }

    /** Nothing stops a číselník IRI from being a concept's own IRI; the concept must survive the link's removal. */
    @Test
    void codeListThatIsAlsoAConcept_losesOnlyItsCodeListStatements() {
        String iri = DEFAULT_NS + "codelist-concept";
        String concept = DEFAULT_NS + "a-concept";
        seedNamedCodeList(seedClass(iri), concept, SHARED_DATASET);
        Resource asConcept = seedClass(concept);

        editor.editConcept(iri, codeListEdit("", ""), model, null);

        assertThat(asConcept.hasProperty(RDF.type, OWL2.Class)).isTrue();
        assertThat(asConcept.hasProperty(SKOS.prefLabel)).isTrue();
        assertThat(asConcept.hasProperty(RDF.type, model.getResource(OFN_NAMESPACE_LEGAL + CISELNIK))).isFalse();
    }

    // ---- code-list completeness: both IRIs are mandatory together (class only) ----

    @Test
    void codeList_rejectsDatasetWithoutCodeListIri() {
        String iri = DEFAULT_NS + "codelist-incomplete-dataset";
        seedClass(iri);
        ClassConceptEditModel m = classModel();
        m.setCodeListDataset("https://data.gov.cz/zdroj/datové-sady/ciselnik-2");

        assertThatThrownBy(() -> editor.editConcept(iri, m, model, null))
                .isExactlyInstanceOf(ConceptValidationException.class)
                .hasMessage("Neplatné hodnoty v úpravě pojmu: Je uvedena datová sada v NKOD, ale chybí IRI číselníku");
    }

    @Test
    void codeList_rejectsCodeListIriWithoutDataset() {
        String iri = DEFAULT_NS + "codelist-incomplete-iri";
        seedClass(iri);
        ClassConceptEditModel m = classModel();
        m.setCodeListIri("https://data.mvcr.gov.cz/zdroj/číselníky/ciselnik-2");

        assertThatThrownBy(() -> editor.editConcept(iri, m, model, null))
                .isExactlyInstanceOf(ConceptValidationException.class)
                .hasMessage("Neplatné hodnoty v úpravě pojmu: "
                        + "Je uvedeno IRI číselníku, ale chybí IRI zastřešující datové sady v NKOD");
    }

    @Test
    void codeList_rejectsMalformedCodeListIri() {
        String iri = DEFAULT_NS + "codelist-malformed-iri";
        seedClass(iri);
        ClassConceptEditModel m = classModel();
        m.setCodeListIri("nikoliv-iri");
        m.setCodeListDataset("https://data.gov.cz/zdroj/datové-sady/ciselnik-3");

        assertThatThrownBy(() -> editor.editConcept(iri, m, model, null))
                .isExactlyInstanceOf(ConceptValidationException.class)
                .hasMessage("Neplatné hodnoty v úpravě pojmu: Neplatné IRI číselníku: nikoliv-iri");
    }

    // ---- updateSuperPropertyList (relationship superRelation): clear ----

    @Test
    void superRelation_clearedWhenEmpty() {
        String iri = DEFAULT_NS + "super-clear";
        Resource r = model.createResource(iri);
        r.addProperty(SKOS.prefLabel, model.createLiteral("Vztah", "cs"));
        r.addProperty(RDF.type, OWL2.ObjectProperty);
        r.addProperty(RDFS.subPropertyOf, model.createResource(DEFAULT_NS + "super"));
        RelationshipConceptEditModel m = relationshipModel();
        m.setSuperRelation(List.of());

        editor.editConcept(iri, m, model, null);
        assertThat(model.getResource(iri).hasProperty(RDFS.subPropertyOf)).isFalse();
    }
}
