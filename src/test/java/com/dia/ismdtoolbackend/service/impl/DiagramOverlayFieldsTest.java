package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.models.diagram.DiagramPendingEdit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatNoException;

/** Which overlay field each concept type can hold. */
class DiagramOverlayFieldsTest {

    private static final String IRI = "https://x/pojem/a";

    private static DiagramPendingEdit only(String field) {
        DiagramPendingEdit e = new DiagramPendingEdit();
        switch (field) {
            case "domain" -> e.setDomain(IRI);
            case "range" -> e.setRange(IRI);
            case "broaderConcept" -> e.setBroaderConcept(List.of(IRI));
            case "exactMatch" -> e.setExactMatch(List.of(IRI));
            case "convertToHierarchy" -> {
                DiagramPendingEdit.ConvertToHierarchy m = new DiagramPendingEdit.ConvertToHierarchy();
                m.setAddBroaderOn(IRI);
                m.setBroader(IRI);
                e.setConvertToHierarchy(m);
            }
            default -> throw new IllegalArgumentException(field);
        }
        return e;
    }

    @ParameterizedTest(name = "{0} on {1} fits: {2}")
    @CsvSource({
            "domain,             TRIDA,     false",
            "domain,             VLASTNOST, true",
            "domain,             VZTAH,     true",
            "range,              TRIDA,     false",
            "range,              VLASTNOST, false",
            "range,              VZTAH,     true",
            "broaderConcept,     TRIDA,     true",
            "broaderConcept,     VLASTNOST, false",
            "broaderConcept,     VZTAH,     false",
            "exactMatch,         TRIDA,     true",
            "exactMatch,         VLASTNOST, true",
            "exactMatch,         VZTAH,     true",
            "exactMatch,         KONCEPT,   false",
            "convertToHierarchy, TRIDA,     false",
            "convertToHierarchy, VLASTNOST, false",
            "convertToHierarchy, VZTAH,     true",
    })
    void eachFieldFitsOnlyItsTypes(String field, ConceptType type, boolean fits) {
        assertThat(DiagramOverlayFields.inapplicable(only(field), type))
                .isEqualTo(fits ? List.of() : List.of(field));
    }

    @Test
    void theRefusalNamesTheConceptTheTypeAndEveryField() {
        DiagramPendingEdit overlay = only("range");
        overlay.setBroaderConcept(List.of(IRI));

        assertThatThrownBy(() -> DiagramOverlayFields.requireApplicable(overlay, ConceptType.VLASTNOST, IRI))
                .isInstanceOf(ConceptValidationException.class)
                .hasMessage("Pojem " + IRI + " typu VLASTNOST nemůže v diagramu nést range, broaderConcept.");
    }

    @Test
    void aConceptWithNoStoredType_isLeftToTheApplier() {
        assertThatNoException().isThrownBy(
                () -> DiagramOverlayFields.requireApplicable(only("convertToHierarchy"), null, IRI));
    }
}
