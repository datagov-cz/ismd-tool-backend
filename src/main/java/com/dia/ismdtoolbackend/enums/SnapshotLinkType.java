package com.dia.ismdtoolbackend.enums;

import org.apache.jena.rdf.model.Property;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;

import java.util.Arrays;
import java.util.Optional;

/**
 * The logical relations through which a local concept may link to a published NKD concept and so
 * acquire a tracked local copy. This is the value stored in {@code NkdConceptSnapshotEntity.linkPredicate}
 * — the <em>logical link type</em>; {@link #predicate()} is the one RDF predicate that writes it.
 *
 * <p>{@code domain} is excluded for every type, and {@code range} for a VLASTNOST, whose range is an XSD
 * datatype. A <strong>VZTAH's</strong> {@code range} is a class, so it may point at a published NKD
 * concept and is snapshotted as {@link #RANGE_TARGET}.
 */
public enum SnapshotLinkType {

    /** Class concept's broader class — writes {@code rdfs:subClassOf}. */
    BROADER_CLASS("broaderClass", RDFS.subClassOf),

    /** Property concept's super-property — writes {@code rdfs:subPropertyOf}. */
    SUPER_PROPERTY("superProperty", RDFS.subPropertyOf),

    /** Relationship concept's super-relation — writes {@code rdfs:subPropertyOf}. */
    SUPER_RELATION("superRelation", RDFS.subPropertyOf),

    /** Cross-vocabulary exact match — writes {@code skos:exactMatch}. */
    EXACT_MATCH("exactMatch", SKOS.exactMatch),

    /**
     * A relationship concept's object class — writes {@code rdfs:range}. VZTAH only; a VLASTNOST's range
     * is a literal datatype, so there is no concept to snapshot.
     */
    RANGE_TARGET("rangeTarget", RDFS.range);

    private final String value;
    private final Property predicate;

    SnapshotLinkType(String value, Property predicate) {
        this.value = value;
        this.predicate = predicate;
    }

    /** The RDF predicate of the owner's link to the NKD concept. */
    public Property predicate() {
        return predicate;
    }

    /** The token stored in {@code NkdConceptSnapshotEntity.linkPredicate} and accepted on the API. */
    public String value() {
        return value;
    }

    /** Resolves a stored/incoming token to a link type, if it is an allowed one. */
    public static Optional<SnapshotLinkType> fromValue(String value) {
        return Arrays.stream(values()).filter(t -> t.value.equals(value)).findFirst();
    }

    public static boolean isAllowed(String value) {
        return fromValue(value).isPresent();
    }
}
