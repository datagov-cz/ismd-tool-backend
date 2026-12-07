package com.dia.ismdtoolbackend.rename;

import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.rename.dto.RenamedReferenceDto;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.utility.editor.RdfLangValues;
import lombok.RequiredArgsConstructor;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.SKOS;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Finds the triples of a vocabulary that still name an IRI a rename took away, derived on read from
 * {@code rename_event} and the vocabulary's current graph. A chain of renames is followed to its last IRI; an IRI
 * that is live again (A→B→A, or recreated) is not reported, nor is one this vocabulary's own graph describes in its
 * namespace: an upload concept kept as inert reference target, whose IRI resolves here. Nothing is stored per reader.
 */
@Component
@RequiredArgsConstructor
public class RenamedReferencesReader {

    static final int CHUNK = 500;
    private static final int MAX_BLANK_DEPTH = 3;

    private final OntologyMetadataRepository ontologyRepository;
    private final ConceptMetadataRepository conceptRepository;
    private final RenameEventRepository renameEventRepository;
    private final JenaTDB2Repository jenaTDB2Repository;

    private record Hit(Statement triple, String oldIri) {
    }

    private record Chain(RenameEvent first, RenameEvent last) {
    }

    /** One vocabulary rename: its rows share the ontology and the time. */
    private record VocabularyRename(Long ontologyId, Instant renamedAt) {
    }

    @Transactional(readOnly = true)
    public List<RenamedReferenceDto> forVocabulary(String slug) {
        OntologyMetadataEntity vocabulary = ontologyRepository.findBySlug(slug)
                .orElseThrow(() -> new OntologyNotFoundException("Slovník " + slug + " nebyl nalezen."));
        Model model = jenaTDB2Repository.fetchGraph(vocabulary.getGraphName());

        Map<String, List<Statement>> byObject = new HashMap<>();
        model.listStatements().forEach(triple -> {
            if (triple.getObject().isURIResource()) {
                byObject.computeIfAbsent(triple.getObject().asResource().getURI(), k -> new ArrayList<>()).add(triple);
            }
        });
        Map<String, List<RenameEvent>> eventsByOldIri = new HashMap<>();
        fetchEvents(byObject.keySet(), eventsByOldIri);
        Set<String> renamedAway = eventsByOldIri.entrySet().stream()
                .filter(e -> !e.getValue().isEmpty()).map(Map.Entry::getKey).collect(Collectors.toSet());
        if (renamedAway.isEmpty()) {
            return List.of();
        }

        Map<String, Chain> chains = new LinkedHashMap<>();
        renamedAway.forEach(oldIri -> chains.put(oldIri, follow(oldIri, eventsByOldIri)));
        Set<String> candidates = new HashSet<>(renamedAway);
        chains.values().forEach(chain -> candidates.add(chain.last().getNewIri()));
        Map<String, ConceptMetadataEntity> liveConcepts = liveConcepts(candidates);
        Map<String, OntologyMetadataEntity> liveVocabularies = liveVocabularies(candidates);

        String ownNamespace = vocabulary.getGraphName() + "/";
        List<Hit> hits = new ArrayList<>();
        renamedAway.stream()
                .filter(iri -> !liveConcepts.containsKey(iri) && !liveVocabularies.containsKey(iri))
                .filter(iri -> !(iri.startsWith(ownNamespace)
                        && model.listStatements(model.createResource(iri), null, (RDFNode) null).hasNext()))
                .forEach(iri -> byObject.get(iri).forEach(triple -> hits.add(new Hit(triple, iri))));
        if (hits.isEmpty()) {
            return List.of();
        }

        Set<String> graphs = new HashSet<>();
        chains.values().forEach(chain -> {
            String end = chain.last().getNewIri();
            Optional.ofNullable(liveConcepts.get(end)).map(ConceptMetadataEntity::getGraphName).ifPresent(graphs::add);
            Optional.ofNullable(liveVocabularies.get(end)).map(OntologyMetadataEntity::getGraphName).ifPresent(graphs::add);
        });
        Map<String, String> vocabularyNames = vocabularyNames(graphs);
        Map<VocabularyRename, Optional<RenameEvent>> vocabularyRows = new HashMap<>();

        return hits.stream()
                .map(hit -> toDto(hit, model, chains.get(hit.oldIri()), liveConcepts, liveVocabularies, vocabularyNames,
                        vocabularyRows))
                .sorted(Comparator.comparing((RenamedReferenceDto d) -> d.referrerIri() == null ? "" : d.referrerIri())
                        .thenComparing(RenamedReferenceDto::property)
                        .thenComparing(RenamedReferenceDto::oldIri))
                .toList();
    }

    private RenamedReferenceDto toDto(Hit hit, Model model, Chain chain, Map<String, ConceptMetadataEntity> liveConcepts,
                                      Map<String, OntologyMetadataEntity> liveVocabularies,
                                      Map<String, String> vocabularyNames,
                                      Map<VocabularyRename, Optional<RenameEvent>> vocabularyRows) {
        String end = chain.last().getNewIri();
        ConceptMetadataEntity concept = liveConcepts.get(end);
        OntologyMetadataEntity vocabulary = liveVocabularies.get(end);
        boolean live = concept != null || vocabulary != null;
        String vocabularyIri = concept != null ? concept.getGraphName() : vocabulary != null ? vocabulary.getGraphName() : null;
        String currentName = concept != null ? concept.getConceptName()
                : vocabulary != null ? vocabularyNames.getOrDefault(end, chain.last().getNewName())
                : chain.last().getNewName();

        RenameEvent first = chain.first();
        String oldVocabularyName = null;
        String newVocabularyName = null;
        if (first.getCause() == RenameCause.VOCABULARY_RENAME) {
            Optional<RenameEvent> vocabularyRow = vocabularyRows.computeIfAbsent(
                    new VocabularyRename(first.getOntologyId(), first.getRenamedAt()),
                    key -> renameEventRepository.findByOntologyIdAndRenamedAtAndEntityType(
                            key.ontologyId(), key.renamedAt(), RenamedEntityType.VOCABULARY).stream().findFirst());
            oldVocabularyName = vocabularyRow.map(RenameEvent::getOldName).orElse(null);
            newVocabularyName = vocabularyRow.map(RenameEvent::getNewName).orElse(null);
        }

        Resource referrer = namedReferrer(model, hit.triple().getSubject());
        return new RenamedReferenceDto(
                referrer == null ? null : referrer.getURI(),
                referrer == null ? null : name(referrer),
                hit.triple().getPredicate().getURI(),
                hit.oldIri(),
                first.getOldName(),
                end,
                currentName,
                vocabularyIri,
                vocabularyIri == null ? null : vocabularyNames.get(vocabularyIri),
                live ? RenamedReferenceStatus.RENAMED : RenamedReferenceStatus.RENAMED_THEN_DELETED,
                first.getEntityType(),
                first.getCause(),
                first.getRenamedAt(),
                oldVocabularyName,
                newVocabularyName);
    }

    /**
     * From an old IRI: the last rename away from it, then at each IRI the first rename after the step that led
     * there, until no later rename leaves it.
     */
    private Chain follow(String oldIri, Map<String, List<RenameEvent>> eventsByOldIri) {
        List<RenameEvent> away = eventsByOldIri.get(oldIri);
        RenameEvent first = away.get(away.size() - 1);
        RenameEvent step = first;
        Set<Long> seen = new HashSet<>();
        seen.add(step.getId());
        while (true) {
            fetchEvents(List.of(step.getNewIri()), eventsByOldIri);
            RenameEvent previous = step;
            Optional<RenameEvent> next = eventsByOldIri.get(previous.getNewIri()).stream()
                    .filter(e -> e.getRenamedAt().isAfter(previous.getRenamedAt())
                            || (e.getRenamedAt().equals(previous.getRenamedAt()) && e.getId() > previous.getId()))
                    .findFirst();
            if (next.isEmpty() || !seen.add(next.get().getId())) {
                return new Chain(first, step);
            }
            step = next.get();
        }
    }

    /** Fills {@code into} with the renames away from each IRI not looked up yet, oldest first; none = empty list. */
    private void fetchEvents(Collection<String> iris, Map<String, List<RenameEvent>> into) {
        List<String> missing = iris.stream().filter(iri -> !into.containsKey(iri)).distinct().toList();
        for (int from = 0; from < missing.size(); from += CHUNK) {
            List<String> chunk = missing.subList(from, Math.min(from + CHUNK, missing.size()));
            chunk.forEach(iri -> into.put(iri, new ArrayList<>()));
            renameEventRepository.findByOldIriInOrderByRenamedAtAscIdAsc(chunk)
                    .forEach(event -> into.get(event.getOldIri()).add(event));
        }
    }

    private Map<String, ConceptMetadataEntity> liveConcepts(Set<String> iris) {
        return conceptRepository.findByConceptIriIn(List.copyOf(iris)).stream()
                .collect(Collectors.toMap(ConceptMetadataEntity::getConceptIri, Function.identity(), (a, b) -> a));
    }

    private Map<String, OntologyMetadataEntity> liveVocabularies(Set<String> iris) {
        return ontologyRepository.findAllByGraphNameIn(List.copyOf(iris)).stream()
                .collect(Collectors.toMap(OntologyMetadataEntity::getGraphName, Function.identity(), (a, b) -> a));
    }

    private Map<String, String> vocabularyNames(Set<String> graphs) {
        if (graphs.isEmpty()) {
            return Map.of();
        }
        Model metadata = jenaTDB2Repository.fetchMetadataProperties(List.copyOf(graphs));
        Map<String, String> names = new HashMap<>();
        graphs.forEach(graph -> {
            String name = name(metadata.getResource(graph));
            if (name != null) {
                names.put(graph, name);
            }
        });
        return names;
    }

    /** The subject itself, or the named resource a blank node (an OWL restriction, a list) hangs from. */
    private static Resource namedReferrer(Model model, Resource subject) {
        Resource current = subject;
        for (int depth = 0; depth < MAX_BLANK_DEPTH && current.isAnon(); depth++) {
            List<Resource> parents = model.listStatements(null, null, current)
                    .mapWith(Statement::getSubject).toList();
            if (parents.isEmpty()) {
                return null;
            }
            current = parents.get(0);
        }
        return current.isURIResource() ? current : null;
    }

    /** The name the editors use: Czech, else untagged, else any {@code skos:prefLabel}; null without one. */
    public static String name(Resource resource) {
        String name = RdfLangValues.preferredName(RdfLangValues.byLanguage(resource, SKOS.prefLabel));
        return name.isBlank() ? null : name.trim();
    }
}
