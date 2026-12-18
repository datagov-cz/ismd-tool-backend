package com.dia.ismdtoolbackend.models;

import lombok.Data;
import lombok.Getter;

@Getter
@Data
public class OntologyEditModel {
    private NameModel nameModel;
    private DescriptionModel descriptionModel;
    /** The vocabulary's {@code revision} the form was loaded at; a save against a newer one answers 409 EDIT_CONFLICT. */
    private Long expectedRevision;
}
