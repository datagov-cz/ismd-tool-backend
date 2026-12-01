package com.dia.ismdtoolbackend.utility.editor;

import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;

import java.util.List;
import java.util.Set;

/**
 * Keeps a concept's unchanged blank-node children (non-legal sources) in the change set. When a delta
 * touches a blank node, {@code FusekiGraphWriter.applyConceptDelta} deletes every blank child of the
 * concept by pattern, because blank nodes cannot be matched by identity.
 * Each surviving
 * blank child is therefore re-staged, link and contents, so TDB2 ends up equal to the edited model.
 */
final class BlankChildRestaging {

    private BlankChildRestaging() {
    }

    static void apply(Resource concept, Set<Statement> toRemove, Set<Statement> toAdd) {
        if (!touchesBlank(toRemove) && !touchesBlank(toAdd)) {
            return;
        }
        for (Statement link : concept.listProperties().toList()) {
            if (!link.getObject().isAnon() || toRemove.contains(link)) {
                continue;
            }
            List<Statement> contents = link.getObject().asResource().listProperties().toList();
            if (contents.stream().anyMatch(toRemove::contains)) {
                continue;
            }
            toAdd.add(link);
            toAdd.addAll(contents);
        }
    }

    private static boolean touchesBlank(Set<Statement> statements) {
        return statements.stream().anyMatch(s -> s.getSubject().isAnon() || s.getObject().isAnon());
    }
}
