package com.dia.ismdtoolbackend.rename.dto;

import com.dia.ismdtoolbackend.models.NameModel;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** The names the edit form would save: merged into the current names as the edit itself merges them. */
public record RenameImpactRequest(
        @NotNull(message = "Název je povinný.") @Valid @Schema(requiredMode = Schema.RequiredMode.REQUIRED) NameModel nameModel) {
}
