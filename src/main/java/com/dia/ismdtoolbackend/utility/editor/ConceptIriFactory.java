package com.dia.ismdtoolbackend.utility.editor;

import com.dia.ismdtoolbackend.utility.DataTypeConverter;
import com.dia.ismdtoolbackend.utility.UtilityMethods;

import static com.dia.ismdtoolbackend.constants.VocabularyConstants.*;

/** IRIs of the code-list values the concept editor writes. */
class ConceptIriFactory {

    /**
     * Maps a governance code-list value to its canonical číselník položka IRI.
     * Returns {@code null} for property names that have no governance code list.
     */
    String generateGovernanceIRI(String value, String propertyName) {
        String sanitized = UtilityMethods.sanitizeForIRI(value);
        return switch (propertyName) {
            case TYP_OBSAHU -> "https://data.dia.gov.cz/zdroj/číselníky/typy-obsahu-údajů/položky/" + sanitized;
            case ZPUSOB_SDILENI -> "https://data.dia.gov.cz/zdroj/číselníky/způsoby-sdílení-údajů/položky/" + sanitized;
            case ZPUSOB_ZISKANI -> "https://data.dia.gov.cz/zdroj/číselníky/způsoby-získání-údajů/položky/" + sanitized;
            default -> null;
        };
    }

    /** True when the value is already a URI; mirrors {@link DataTypeConverter#isUri(String)}. */
    boolean isUri(String value) {
        return DataTypeConverter.isUri(value);
    }
}
