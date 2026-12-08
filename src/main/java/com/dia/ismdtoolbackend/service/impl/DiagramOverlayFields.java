package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.models.diagram.DiagramPendingEdit;

import java.util.ArrayList;
import java.util.List;

/**
 * Which overlay fields each concept type can hold. The applier's edit model copies only its type's fields, so a
 * field outside them would be dropped while the change still reported success; an op-6 marker outside a VZTAH
 * would delete the concept it is staged on. Checked at Save and again at Převzít, since a stored row outlives
 * the request that staged it.
 */
final class DiagramOverlayFields {

    private DiagramOverlayFields() {
    }

    /** The fields the overlay sets that {@code type} cannot hold, in a fixed order; empty when it fits. */
    static List<String> inapplicable(DiagramPendingEdit overlay, ConceptType type) {
        List<String> fields = new ArrayList<>();
        if (overlay.getDomain() != null && type != ConceptType.VLASTNOST && type != ConceptType.VZTAH) {
            fields.add("domain");
        }
        if (overlay.getRange() != null && type != ConceptType.VZTAH) {
            fields.add("range");
        }
        if (overlay.getBroaderConcept() != null && type != ConceptType.TRIDA) {
            fields.add("broaderConcept");
        }
        if (overlay.getExactMatch() != null && type == ConceptType.KONCEPT) {
            fields.add("exactMatch");
        }
        if (overlay.getConvertToHierarchy() != null && type != ConceptType.VZTAH) {
            fields.add("convertToHierarchy");
        }
        return fields;
    }

    /**
     * @throws ConceptValidationException when the overlay sets a field {@code type} cannot hold; a concept
     *                                    with no stored type is left to the applier
     */
    static void requireApplicable(DiagramPendingEdit overlay, ConceptType type, String conceptIri) {
        if (type == null) {
            return;
        }
        List<String> fields = inapplicable(overlay, type);
        if (!fields.isEmpty()) {
            throw new ConceptValidationException("Pojem " + conceptIri + " typu " + type.getValue()
                    + " nemůže v diagramu nést " + String.join(", ", fields) + ".");
        }
    }
}
