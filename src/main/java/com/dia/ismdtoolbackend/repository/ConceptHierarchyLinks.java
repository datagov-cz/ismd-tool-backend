package com.dia.ismdtoolbackend.repository;

import java.util.List;

/** One concept's hierarchy link targets and {@code rdfs:domain}, as raw IRIs; domain is null when absent. */
public record ConceptHierarchyLinks(List<String> broader, List<String> exactMatch, String domain) {

    public ConceptHierarchyLinks(List<String> broader, List<String> exactMatch) {
        this(broader, exactMatch, null);
    }

    public static ConceptHierarchyLinks empty() {
        return new ConceptHierarchyLinks(List.of(), List.of());
    }
}
