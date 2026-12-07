package com.dia.ismdtoolbackend.rename;

/** Where a reference to a renamed IRI leads now. */
public enum RenamedReferenceStatus {
    /** The last IRI of the rename chain is a live concept or vocabulary. */
    RENAMED,
    /** The last IRI of the rename chain no longer exists: renamed, then deleted. */
    RENAMED_THEN_DELETED
}
