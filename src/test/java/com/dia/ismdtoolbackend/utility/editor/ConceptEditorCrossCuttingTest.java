package com.dia.ismdtoolbackend.utility.editor;

import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.models.NameModel;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static com.dia.ismdtoolbackend.constants.VocabularyConstants.*;

/** Edit behavior shared by every concept type: type change and null-means-unchanged. */
class ConceptEditorCrossCuttingTest extends ConceptEditorTestBase {
    @Test
    void editConcept_ShouldChangeType_WhenNameStaysTheSame() {
        String conceptIri = DEFAULT_NS + "class-d1";
        Resource existing = model.createResource(conceptIri);
        existing.addProperty(SKOS.prefLabel, model.createLiteral("Same name", "cs"));
        existing.addProperty(RDF.type, OWL2.Class);
        existing.addProperty(RDF.type, model.getResource(OfnIris.TYP_OBJEKTU_PRAVA));

        NameModel sameName = createNameModel("cs", "Same name");
        classConceptEditModel.setNameModel(sameName);
        classConceptEditModel.setType("subjekt");

        conceptEditor.editConcept(conceptIri, classConceptEditModel, model);

        Resource updated = model.getResource(conceptIri);
        Resource tspType = model.getResource(OfnIris.TYP_SUBJEKTU_PRAVA);
        Resource topType = model.getResource(OfnIris.TYP_OBJEKTU_PRAVA);
        assertThat(updated.hasProperty(RDF.type, tspType)).isTrue();
        assertThat(updated.hasProperty(RDF.type, topType)).isFalse();
    }

    @Test
    void editConcept_ShouldNotRemoveExistingData_WhenEditFieldsAreNull() {
        String conceptIri = DEFAULT_NS + "class-d2";
        Resource existing = model.createResource(conceptIri);
        existing.addProperty(SKOS.prefLabel, model.createLiteral("Class d2", "cs"));
        existing.addProperty(RDF.type, OWL2.Class);
        existing.addProperty(RDF.type, model.getResource(OfnIris.TYP_OBJEKTU_PRAVA));

        Property descProperty = model.createProperty("http://purl.org/dc/terms/description");
        existing.addProperty(descProperty, model.createLiteral("Existing description", "cs"));
        existing.addProperty(SKOS.definition, model.createLiteral("Existing definition", "cs"));
        existing.addProperty(SKOS.altLabel, model.createLiteral("Existing alt", "cs"));

        Property exactMatchProp = model.createProperty("http://www.w3.org/2004/02/skos/core#exactMatch");
        existing.addProperty(exactMatchProp, model.createResource("https://example.com/existing-match"));

        Property ppdfProperty = model.createProperty(DEFAULT_NS + AGENDOVY_104 + JE_PPDF_LONG);
        existing.addProperty(ppdfProperty, model.createLiteral("true"));

        long originalStatementCount = model.size();

        ConceptEditor.EditResult result =
                conceptEditor.editConcept(conceptIri, classConceptEditModel, model);

        assertThat(result.changesCount).isEqualTo(0);

        Resource updated = model.getResource(conceptIri);
        assertThat(updated.hasProperty(SKOS.prefLabel)).isTrue();
        assertThat(updated.hasProperty(RDF.type, OWL2.Class)).isTrue();
        assertThat(updated.hasProperty(RDF.type, model.getResource(OfnIris.TYP_OBJEKTU_PRAVA))).isTrue();
        assertThat(updated.hasProperty(descProperty)).isTrue();
        assertThat(updated.hasProperty(SKOS.definition)).isTrue();
        assertThat(updated.hasProperty(SKOS.altLabel)).isTrue();
        assertThat(updated.hasProperty(exactMatchProp)).isTrue();
        assertThat(updated.hasProperty(ppdfProperty)).isTrue();
        assertThat(model.size()).isEqualTo(originalStatementCount);
    }
}
