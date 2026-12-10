package com.dia.ismdtoolbackend.utility.validation;

import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.models.OntologyDetailModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static com.dia.ismdtoolbackend.testsupport.fixtures.Texts.name;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UsableNameRuleTest {

    @ParameterizedTest
    @ValueSource(strings = {"Auto", "řidič", "Č", "7", "R2-D2", " ? a ? ", "Ж", "名"})
    void aLetterOrDigitAnywhere_isUsable(String name) {
        assertThat(UsableNameRule.isUsable(name)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"???", "___", ":::", "- . -", "½²", "́", "🚗", "!@#$%^&*()"})
    void onlyOtherCharacters_isNotUsable(String name) {
        assertThat(UsableNameRule.isUsable(name)).isFalse();
    }

    @Test
    void blankValuesRemoveALanguage_andAreNotChecked() {
        Map<String, String> names = new HashMap<>();
        names.put("cs", "Auto");
        names.put("en", " ");
        names.put("de", null);

        assertThat(UsableNameRule.unusable(name(names))).isEmpty();
        assertThat(UsableNameRule.unusable((com.dia.ismdtoolbackend.models.NameModel) null)).isEmpty();
    }

    @Test
    void anUnusableNameInAnyLanguage_isRefused() {
        assertThatThrownBy(() -> UsableNameRule.requireVocabularyName(name(Map.of("cs", "Silnice", "en", "???"))))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining("???");
        assertThatThrownBy(() -> UsableNameRule.requireVocabularyName(java.util.List.of("Road", "___")))
                .isInstanceOf(OntologyValidationException.class);
        assertThatCode(() -> UsableNameRule.requireVocabularyName(name("cs", "Silnice"))).doesNotThrowAnyException();
    }

    @Test
    void anUploadedConcept_isCheckedThroughTheSameView() {
        OntologyDetailModel.ConceptDetailModel uploaded = OntologyDetailModel.ConceptDetailModel.builder()
                .name(Map.of("cs", "???")).build();

        assertThat(ConceptInputValidator.validate(ConceptInputView.of(uploaded, ConceptType.TRIDA, null, null)))
                .extracting(ConceptInputValidator.InvalidInput::reason)
                .containsExactly(UsableNameRule.REASON);
    }

    @Test
    void conceptCreateAndEdit_reportTheName() {
        ClassConceptModel create = new ClassConceptModel();
        create.setNameModel(name("cs", "???"));
        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("TRIDA");
        edit.setNameModel(name("", "!!!"));

        assertThat(ConceptInputValidator.validate(create)).extracting(ConceptInputValidator.InvalidInput::field)
                .containsExactly("nameModel");
        assertThat(ConceptInputValidator.validate(ConceptInputView.of(edit))).extracting(ConceptInputValidator.InvalidInput::value)
                .containsExactly("!!!");
    }
}
