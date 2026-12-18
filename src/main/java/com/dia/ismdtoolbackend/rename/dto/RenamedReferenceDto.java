package com.dia.ismdtoolbackend.rename.dto;

import com.dia.ismdtoolbackend.rename.RenameCause;
import com.dia.ismdtoolbackend.rename.RenamedEntityType;
import com.dia.ismdtoolbackend.rename.RenamedReferenceStatus;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;

/**
 * A triple of the vocabulary that still names an IRI a rename took away. Information only: nothing is rewritten.
 * Names are Czech; {@code renamedAt}, {@code cause} and {@code oldName} describe the rename that took
 * {@code oldIri} away, {@code current*} the end of its rename chain.
 */
public record RenamedReferenceDto(
        @Schema(description = "Pojem slovníku, který odkaz drží; null, když jej nelze určit")
        String referrerIri,
        String referrerName,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Vlastnost, která odkaz nese")
        String property,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String oldIri,
        String oldName,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String currentIri,
        String currentName,
        @Schema(description = "Slovník, ve kterém je pojem nyní; null po smazání") String vocabularyIri,
        String vocabularyName,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) RenamedReferenceStatus status,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) RenamedEntityType entityType,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) RenameCause cause,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant renamedAt,
        @Schema(description = "Při přejmenování slovníku: jeho název před ním") String oldVocabularyName,
        @Schema(description = "Při přejmenování slovníku: jeho název po něm") String newVocabularyName
) {
}
