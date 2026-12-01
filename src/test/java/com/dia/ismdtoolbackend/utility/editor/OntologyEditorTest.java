package com.dia.ismdtoolbackend.utility.editor;

import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import com.dia.ismdtoolbackend.testsupport.rdf.Ttl;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.DatasetFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Ontology edits through {@link OntologyEditor}: name and description. */
class OntologyEditorTest {

    private static final String IRI = "https://example.com/vocab/ontology";

    private OntologyEditor ontologyEditor;
    private Model model;

    @BeforeEach
    void setUp() {
        ontologyEditor = new OntologyEditor();
        model = ModelFactory.createDefaultModel();
    }

    private static OntologyEditModel edit(String newCsName, Map<String, String> description) {
        OntologyEditModel editModel = new OntologyEditModel();
        editModel.setNameModel(newCsName == null ? null : Texts.name("cs", newCsName));
        editModel.setDescriptionModel(description == null ? null : Texts.description(description));
        return editModel;
    }

    private static Map<String, String> cs(String value) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("cs", value);
        return map;
    }

    private void assertModelIs(String turtle) {
        Model expected = Ttl.parse(turtle);
        assertThat(model.isIsomorphicWith(expected))
                .as("missing: %s%nextra: %s", expected.difference(model), model.difference(expected))
                .isTrue();
    }

    /** The IRI is permanent: only the vocabulary's own labels change. */
    @Test
    void aNewNameReplacesTheLabelAndTouchesNoIri() {
        Ttl.add(model, """
                <%1$s> skos:prefLabel "Old name"@cs ; dct:description "Popis"@cs ; <http://example.com/has> <%1$s/pojem/a> .
                <%1$s/pojem/a> a skos:Concept ; skos:inScheme <%1$s> ; rdfs:subClassOf <%1$s/pojem/b> .
                <%1$s/pojem/b> a skos:Concept ; skos:inScheme <%1$s> .
                """.formatted(IRI));

        ontologyEditor.editOntology(edit("New ontology", null), model, IRI);

        assertModelIs("""
                <%1$s> skos:prefLabel "New ontology"@cs ; dct:description "Popis"@cs ; <http://example.com/has> <%1$s/pojem/a> .
                <%1$s/pojem/a> a skos:Concept ; skos:inScheme <%1$s> ; rdfs:subClassOf <%1$s/pojem/b> .
                <%1$s/pojem/b> a skos:Concept ; skos:inScheme <%1$s> .
                """.formatted(IRI));
    }

    @Test
    void nameAndClearedDescriptionInOneEdit() {
        Ttl.add(model, "<%s> skos:prefLabel \"Old name\"@cs ; dct:description \"Popis\"@cs .".formatted(IRI));

        ontologyEditor.editOntology(edit("New ontology", Map.of()), model, IRI);

        assertModelIs("<%s> skos:prefLabel \"New ontology\"@cs .".formatted(IRI));
    }

    @Nested
    class Labels {

        @Test
        void blankDescriptionRemovesIt() {
            Ttl.add(model, "<%s> skos:prefLabel \"Slovník\"@cs ; dct:description \"Popis\"@cs .".formatted(IRI));

            ontologyEditor.editOntology(edit(null, cs("")), model, IRI);

            assertModelIs("<%s> skos:prefLabel \"Slovník\"@cs .".formatted(IRI));
        }

        @Test
        void newDescriptionReplacesTheOldOne() {
            Ttl.add(model, "<%s> skos:prefLabel \"Slovník\"@cs ; dct:description \"Old\"@cs .".formatted(IRI));

            ontologyEditor.editOntology(edit(null, cs("Updated")), model, IRI);

            assertModelIs("<%s> skos:prefLabel \"Slovník\"@cs ; dct:description \"Updated\"@cs .".formatted(IRI));
        }

        @Test
        void descriptionEditMergesPerLanguage() {
            Ttl.add(model, """
                    <%s> skos:prefLabel "Slovník"@cs ; dct:description "Popis"@cs, "Description"@en .
                    """.formatted(IRI));
            Map<String, String> description = new LinkedHashMap<>();
            description.put("en", "New description");
            description.put("de", " ");

            ontologyEditor.editOntology(edit(null, description), model, IRI);

            assertModelIs("""
                    <%s> skos:prefLabel "Slovník"@cs ; dct:description "Popis"@cs, "New description"@en .
                    """.formatted(IRI));
        }

        @Test
        void emptyDescriptionMapOnAnUndescribedVocabularyChangesNothing() {
            Ttl.add(model, "<%s> skos:prefLabel \"Slovník\"@cs .".formatted(IRI));

            ontologyEditor.editOntology(edit(null, Map.of()), model, IRI);

            assertModelIs("<%s> skos:prefLabel \"Slovník\"@cs .".formatted(IRI));
        }

        @Test
        void englishNameIsAddedNextToTheCzechOne() {
            Ttl.add(model, "<%s> skos:prefLabel \"Slovník\"@cs .".formatted(IRI));
            OntologyEditModel editModel = new OntologyEditModel();
            editModel.setNameModel(Texts.name(Map.of("cs", "Slovník", "en", "Vocabulary")));

            ontologyEditor.editOntology(editModel, model, IRI);

            assertModelIs("<%s> skos:prefLabel \"Slovník\"@cs, \"Vocabulary\"@en .".formatted(IRI));
        }

        @Test
        void editWithNeitherNameNorDescriptionChangesNothing() {
            Ttl.add(model, "<%s> skos:prefLabel \"Slovník\"@cs .".formatted(IRI));

            ontologyEditor.editOntology(new OntologyEditModel(), model, IRI);

            assertModelIs("<%s> skos:prefLabel \"Slovník\"@cs .".formatted(IRI));
        }
    }

    @Nested
    class Failures {

        @Test
        void vocabularyMissingFromTheModelIsRejected() {
            assertThatThrownBy(() -> ontologyEditor.editOntology(edit("X", null), model, IRI))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Ontology with IRI " + IRI + " not found in the model");
        }

        @Test
        void transactionalModelIsCommittedOnSuccess() {
            Dataset dataset = DatasetFactory.createTxnMem();
            dataset.executeWrite(() -> Ttl.add(dataset.getDefaultModel(),
                    "<%s> skos:prefLabel \"Old name\"@cs .".formatted(IRI)));
            Model txnModel = dataset.getDefaultModel();

            ontologyEditor.editOntology(edit("New ontology", null), txnModel, IRI);

            assertThat(dataset.isInTransaction()).isFalse();
            assertThat(dataset.calculateRead(() -> txnModel.isIsomorphicWith(
                    Ttl.parse("<%s> skos:prefLabel \"New ontology\"@cs .".formatted(IRI))))).isTrue();
        }

        @Test
        void failureWhileStagingIsWrappedAndRolledBack() {
            Dataset dataset = DatasetFactory.createTxnMem();
            dataset.executeWrite(() -> Ttl.add(dataset.getDefaultModel(),
                    "<%s> skos:prefLabel \"Slovník\"@cs .".formatted(IRI)));
            Model txnModel = dataset.getDefaultModel();
            Model before = dataset.calculateRead(() -> ModelFactory.createDefaultModel().add(txnModel));
            OntologyEditModel failing = new OntologyEditModel() {
                @Override
                public com.dia.ismdtoolbackend.models.DescriptionModel getDescriptionModel() {
                    throw new IllegalStateException("boom");
                }
            };

            assertThatThrownBy(() -> ontologyEditor.editOntology(failing, txnModel, IRI))
                    .isExactlyInstanceOf(OntologyProcessingException.class)
                    .hasMessage("Failed to edit ontology: " + IRI)
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("boom");
            assertThat(dataset.isInTransaction()).isFalse();
            assertThat(dataset.calculateRead(() -> txnModel.isIsomorphicWith(before))).isTrue();
        }
    }
}
