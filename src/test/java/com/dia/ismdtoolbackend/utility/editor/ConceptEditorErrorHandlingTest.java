package com.dia.ismdtoolbackend.utility.editor;

import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import com.dia.ismdtoolbackend.testsupport.rdf.Ttl;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.junit.jupiter.api.Test;

import static com.dia.ismdtoolbackend.constants.VocabularyConstants.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Rejections of {@link ConceptEditor#editConcept}. */
class ConceptEditorErrorHandlingTest extends ConceptEditorTestBase {

    private static final String OLD_IRI = "https://slovnik.gov.cz/pojem/old-class";
    @Test
    void conceptMissingFromTheModelIsRejected() {
        String missingIri = DEFAULT_NS + "missing-concept";

        assertThatThrownBy(() -> conceptEditor.editConcept(missingIri, classConceptEditModel, model))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Concept with IRI " + missingIri + " not found in the model");
    }

    private static final String SCHEME = "https://example.org/slovník";

    private void seedTwoClasses(String otherScheme, String firstName, String secondName) {
        Ttl.add(model, """
                <%1$s> a owl:Class ; skos:inScheme <%2$s> ; skos:prefLabel "%4$s"@cs .
                <https://example.org/jiný> a owl:Class ; skos:inScheme <%3$s> ; skos:prefLabel "%5$s"@cs .
                """.formatted(OLD_IRI, SCHEME, otherScheme, firstName, secondName));
    }

    @Test
    void theNameOfAnotherConceptOfTheVocabularyIsRejectedWithoutAWrite() {
        seedTwoClasses(SCHEME, "Pes", "Kočka");
        Model before = ModelFactory.createDefaultModel().add(model);
        classConceptEditModel.setNameModel(Texts.name("cs", " kočka "));

        assertThatThrownBy(() -> conceptEditor.editConcept(OLD_IRI, classConceptEditModel, model))
                .isExactlyInstanceOf(ConceptValidationException.class)
                .hasMessageContaining("https://example.org/jiný");
        assertThat(model.isIsomorphicWith(before)).isTrue();
    }

    @Test
    void theNameOfAConceptOfAnotherVocabularyIsAllowed() {
        seedTwoClasses("https://example.org/cizí", "Pes", "Kočka");
        classConceptEditModel.setNameModel(Texts.name("cs", "Kočka"));

        assertThat(conceptEditor.editConcept(OLD_IRI, classConceptEditModel, model).name).isEqualTo("Kočka");
    }

    /** An uploaded vocabulary may hold two equal names; saving a full form must still work. */
    @Test
    void anUnchangedEqualNameIsAllowed() {
        seedTwoClasses(SCHEME, "Pes", "Pes");
        classConceptEditModel.setNameModel(Texts.name("cs", "Pes"));
        classConceptEditModel.setDefinitionModel(Texts.definition("cs", "Zvíře"));

        assertThat(conceptEditor.editConcept(OLD_IRI, classConceptEditModel, model).changesCount).isEqualTo(1);
    }
}
