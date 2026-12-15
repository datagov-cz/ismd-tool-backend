package com.dia.ismdtoolbackend.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * One concept of an uploaded vocabulary that was not imported.
 *
 * @param iri          the concept's IRI
 * @param reason       why it was left out
 * @param referencedBy the IRIs of the concepts in the file that reference it; when not empty, the concept stays in
 *                     the vocabulary's data as a reference target only (not listed among its concepts, not editable)
 */
public record RejectedConceptDto(
        String iri,
        String reason,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> referencedBy
) {
    public RejectedConceptDto {
        referencedBy = referencedBy == null ? List.of() : List.copyOf(referencedBy);
    }

    public RejectedConceptDto(String iri, String reason) {
        this(iri, reason, List.of());
    }

    public RejectedConceptDto withReferencedBy(List<String> referencers) {
        return new RejectedConceptDto(iri, reason, referencers);
    }
}
