package com.dia.ismdtoolbackend.rename.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * What saving the proposed name would leave pointing at old IRIs. {@code renamed=false}: the IRI stays, nothing was
 * checked. Counts are referring resources, from at most 500 triples per store and 100 IRIs.
 */
public record RenameImpactDto(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean renamed,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String oldIri,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String newIri,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Pojmy, které se přesunou se slovníkem; 0 u pojmu")
        int movedConcepts,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ReferencingVocabularyDto> ismd,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int nkdReferences,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "false: NKD neodpověděl, odkazy z NKD nejsou ověřené")
        boolean nkdAnswered
) {
    /** Another ISMD graph naming an old IRI; id and slug are null for a graph without a vocabulary row. */
    public record ReferencingVocabularyDto(
            Long ontologyId,
            String slug,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String graphName,
            String name,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int references) {
    }
}
