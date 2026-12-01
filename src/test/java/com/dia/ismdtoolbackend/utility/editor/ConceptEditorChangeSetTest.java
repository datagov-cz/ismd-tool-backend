package com.dia.ismdtoolbackend.utility.editor;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.Test;

import static com.dia.ismdtoolbackend.constants.VocabularyConstants.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins {@link ConceptEditor.EditResult}'s {@code statementsToRemove} /
 * {@code statementsToAdd} as a faithful diff of the edit. The outbox write path enqueues a
 * concept-scoped {@code DELETE(remove)/INSERT(add)} delta built from these sets instead of a
 * whole-graph replace, so the sets must reproduce the editor's in-place mutation exactly — applying
 * them to the pre-edit graph must yield the post-edit graph. If this drifts, the relay would write
 * a different graph than the synchronous path did.
 */
class ConceptEditorChangeSetTest extends ConceptEditorTestBase {

    /** Applies the editor's change sets to {@code preEdit} and asserts the result is isomorphic to the editor's in-place mutation ({@code postEdit}). */
    private void assertDeltaReproducesEdit(Model preEdit, Model postEdit, ConceptEditor.EditResult result) {
        Model rebuilt = ModelFactory.createDefaultModel().add(preEdit);
        rebuilt.remove(result.statementsToRemove.toArray(new Statement[0]));
        rebuilt.add(result.statementsToAdd.toArray(new Statement[0]));
        assertThat(rebuilt.isIsomorphicWith(postEdit))
                .as("Applying the change sets to the pre-edit graph must reproduce the editor's mutation.\n"
                        + "Missing from rebuilt: " + postEdit.difference(rebuilt) + "\n"
                        + "Extra in rebuilt: " + rebuilt.difference(postEdit))
                .isTrue();
    }

    // Field-only edit : the delta must reproduce the mutation and touch only changed triples.
    @Test
    void changeSets_ReproduceEdit_OnFieldOnlyEdit() {
        String conceptIri = DEFAULT_NS + "class-1";
        Resource existing = model.createResource(conceptIri);
        existing.addProperty(SKOS.prefLabel, model.createLiteral("Class", "cs"));
        existing.addProperty(RDF.type, OWL2.Class);
        existing.addProperty(SKOS.definition, model.createLiteral("Old definition", "cs"));

        Model preEdit = ModelFactory.createDefaultModel().add(model);

        classConceptEditModel.setDefinitionModel(createDefinitionModel("cs", "New definition"));

        ConceptEditor.EditResult result = conceptEditor.editConcept(conceptIri, classConceptEditModel, model);

        assertThat(result.statementsToRemove.isEmpty() && result.statementsToAdd.isEmpty())
                .as("A real field change must produce a non-empty delta")
                .isFalse();
        assertThat(result.changesCount).isEqualTo(result.statementsToRemove.size() + result.statementsToAdd.size());
        assertDeltaReproducesEdit(preEdit, model, result);
    }

    // The IRI is permanent: a name edit replaces the label and touches no link, whatever the identifier says.
    @Test
    void changeSets_OfANameEdit_HoldOnlyTheLabel() {
        String iri = "https://slovnik.gov.cz/pojem/old-class";
        Resource existing = model.createResource(iri);
        existing.addProperty(SKOS.prefLabel, model.createLiteral("Old name", "cs"));
        existing.addProperty(RDF.type, OWL2.Class);
        model.createResource("https://slovnik.gov.cz/pojem/other").addProperty(RDFS.domain, existing);
        Model preEdit = ModelFactory.createDefaultModel().add(model);
        classConceptEditModel.setNameModel(createNameModel("cs", "New name"));
        classConceptEditModel.setIdentifier("https://slovnik.gov.cz/pojem/new-class");
        classConceptEditModel.setNamespace("https://example.org/");

        ConceptEditor.EditResult result = conceptEditor.editConcept(iri, classConceptEditModel, model);

        assertThat(result.statementsToRemove).containsExactly(
                model.createStatement(existing, SKOS.prefLabel, model.createLiteral("Old name", "cs")));
        assertThat(result.statementsToAdd).containsExactly(
                model.createStatement(existing, SKOS.prefLabel, model.createLiteral("New name", "cs")));
        assertDeltaReproducesEdit(preEdit, model, result);
    }

    @Test
    void theResultNameIsTheCzechOneOfTheMergedLabels() {
        Resource existing = model.createResource("https://slovnik.gov.cz/pojem/osoba");
        existing.addProperty(RDF.type, OWL2.Class);
        existing.addProperty(SKOS.prefLabel, model.createLiteral("Osoba", "cs"));
        classConceptEditModel.setNameModel(createNameModel("en", "Person"));

        assertThat(conceptEditor.editConcept(existing.getURI(), classConceptEditModel, model).name).isEqualTo("Osoba");
    }

    // No-op edit (nothing changes): delta is empty and reproduces (trivially) the unchanged graph.
    @Test
    void changeSets_Empty_OnNoOpEdit() {
        String conceptIri = DEFAULT_NS + "class-1";
        Resource existing = model.createResource(conceptIri);
        existing.addProperty(SKOS.prefLabel, model.createLiteral("Class", "cs"));
        existing.addProperty(RDF.type, OWL2.Class);

        Model preEdit = ModelFactory.createDefaultModel().add(model);

        ConceptEditor.EditResult result = conceptEditor.editConcept(conceptIri, classConceptEditModel, model);

        assertThat(result.statementsToRemove).isEmpty();
        assertThat(result.statementsToAdd).isEmpty();
        assertThat(result.changesCount).isEqualTo(0);
        assertDeltaReproducesEdit(preEdit, model, result);
    }
}