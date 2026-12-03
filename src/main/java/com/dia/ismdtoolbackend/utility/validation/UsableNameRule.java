package com.dia.ismdtoolbackend.utility.validation;

import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.NameModel;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * A name must contain a letter or a digit, the characters an IRI keeps (see {@code UtilityMethods.sanitizeForIRI}).
 * A name of only other characters ({@code ???}, {@code ___}) gives no usable IRI. Only sent names are checked: a blank
 * value removes a language and is no name.
 */
public final class UsableNameRule {

    public static final String REASON = "název musí obsahovat alespoň jedno písmeno nebo číslici";

    private UsableNameRule() {
    }

    /** Checked per UTF-16 unit, as the IRI sanitizer reads names. */
    public static boolean isUsable(String name) {
        return name != null && name.chars().anyMatch(c -> Character.isLetter((char) c) || Character.isDigit((char) c));
    }

    /** The sent, non-blank name values without a letter or digit. */
    public static List<String> unusable(NameModel nameModel) {
        return unusable(nameModel == null ? null : nameModel.getName());
    }

    /** As above, for names by language. */
    public static List<String> unusable(Map<String, String> names) {
        return names == null ? List.of() : unusable(names.values());
    }

    /** As above, for name values. */
    public static List<String> unusable(Collection<String> names) {
        return names.stream()
                .filter(value -> value != null && !value.isBlank() && !isUsable(value))
                .toList();
    }

    /** @throws OntologyValidationException when a sent vocabulary name has no letter or digit */
    public static void requireVocabularyName(NameModel nameModel) {
        Map<String, String> names = nameModel == null ? null : nameModel.getName();
        requireVocabularyName(names == null ? List.<String>of() : names.values());
    }

    /** As above, for name values (an uploaded vocabulary's labels). */
    public static void requireVocabularyName(Collection<String> names) {
        List<String> unusable = unusable(names);
        if (!unusable.isEmpty()) {
            throw new OntologyValidationException("Neplatný název slovníku " + unusable + ": " + REASON + ".");
        }
    }
}
