package com.dia.ismdtoolbackend.utility.upload;

import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.SKOS;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Upload step: removes owned concepts left without {@code skos:inScheme} (excluded by the user or
 * rejected, including owned resources with only an OWL kind) that nothing kept references, so "no metadata row ⇒ no
 * owned RDF" holds. One referenced from a kept resource stays as inert context, so no reference is left pointing at a
 * bodiless IRI. References among removed concepts (chains, cycles) keep nothing.
 *
 * <p>The result names, for each concept kept this way, the resources that reference it, so the upload can tell
 * the user why a rejected concept is still in the graph.
 */
@Slf4j
public final class ExcludedConceptPruning {

    private ExcludedConceptPruning() {
    }

    /**
     * @param pruned      the number of concepts removed
     * @param referencers excluded concept IRI kept as a reference → the IRIs of the kept resources referencing it,
     *                    sorted; removed concepts are absent
     */
    public record Result(int pruned, Map<String, List<String>> referencers) {
        public Result {
            referencers = Map.copyOf(referencers);
        }
    }

    public static Result apply(Model model, String graphName) {
        OwnedConcepts.requireGraphName(graphName);
        Set<Resource> candidates = new LinkedHashSet<>(OwnedConcepts.of(model, graphName));
        candidates.addAll(OwnedConcepts.withOnlyAnOwlKind(model, graphName));
        Set<Resource> excluded = new LinkedHashSet<>();
        candidates.stream().filter(concept -> !concept.hasProperty(SKOS.inScheme)).forEach(excluded::add);
        Set<Resource> unreferenced = new LinkedHashSet<>(excluded);
        boolean changed = true;
        while (changed) {
            changed = unreferenced.removeIf(concept -> isReferencedFromKept(model, concept, unreferenced));
        }
        Map<String, List<String>> referencers = new LinkedHashMap<>();
        excluded.stream().filter(concept -> !unreferenced.contains(concept))
                .forEach(concept -> referencers.put(concept.getURI(), keptReferencers(model, concept, unreferenced)));
        unreferenced.forEach(concept -> remove(model, concept));
        if (!unreferenced.isEmpty()) {
            log.info("Pruned {} unreferenced excluded concept(s) from {}", unreferenced.size(), graphName);
        }
        return new Result(unreferenced.size(), referencers);
    }

    /** The IRIs of the kept resources referencing the concept, blank nodes resolved to the IRIs they hang from. */
    private static List<String> keptReferencers(Model model, Resource concept, Set<Resource> removed) {
        return model.listStatements(null, null, concept).toList().stream()
                .flatMap(statement -> owners(model, statement.getSubject()).stream())
                .filter(owner -> owner.isURIResource() && !owner.equals(concept) && !removed.contains(owner))
                .map(Resource::getURI)
                .distinct()
                .sorted()
                .toList();
    }

    /**
     * Removes the concept with its blank children (provisions, time instants, digital objects), nested ones
     * included. A blank node that anything outside the concept also references is kept.
     */
    private static void remove(Model model, Resource concept) {
        Set<Resource> body = new LinkedHashSet<>();
        body.add(concept);
        Deque<Resource> toVisit = new ArrayDeque<>(List.of(concept));
        while (!toVisit.isEmpty()) {
            for (Statement statement : model.listStatements(toVisit.pop(), null, (RDFNode) null).toList()) {
                RDFNode object = statement.getObject();
                if (object.isAnon() && body.add(object.asResource())) {
                    toVisit.push(object.asResource());
                }
            }
        }
        body.removeIf(node -> node.isAnon() && model.listStatements(null, null, node).toList().stream()
                .anyMatch(statement -> !body.contains(statement.getSubject())));
        body.forEach(node -> model.removeAll(node, null, null));
    }

    /** Referenced by a resource outside {@code removed}; a blank subject counts as the IRIs it hangs from. */
    private static boolean isReferencedFromKept(Model model, Resource concept, Set<Resource> removed) {
        for (Statement statement : model.listStatements(null, null, concept).toList()) {
            if (owners(model, statement.getSubject()).stream()
                    .anyMatch(owner -> !owner.equals(concept) && !removed.contains(owner))) {
                return true;
            }
        }
        return false;
    }

    /** The IRI resources a node hangs from: itself, or for a blank node the IRIs above it. A floating blank keeps it. */
    private static Set<Resource> owners(Model model, Resource node) {
        Set<Resource> owners = new LinkedHashSet<>();
        Set<Resource> seen = new LinkedHashSet<>();
        Deque<Resource> toVisit = new ArrayDeque<>(List.of(node));
        while (!toVisit.isEmpty()) {
            Resource current = toVisit.pop();
            if (!current.isAnon()) {
                owners.add(current);
            } else if (seen.add(current)) {
                List<Statement> parents = model.listStatements(null, null, current).toList();
                if (parents.isEmpty()) {
                    owners.add(current);
                }
                parents.forEach(parent -> toVisit.push(parent.getSubject()));
            }
        }
        return owners;
    }
}
