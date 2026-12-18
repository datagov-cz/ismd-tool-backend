package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.ConceptNotFoundException;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.exception.OntologyProcessingException;
import com.dia.ismdtoolbackend.exception.RdfDataMissingException;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.rename.RenamedReferencesReader;
import com.dia.ismdtoolbackend.rename.dto.RenameImpactDto;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.IriReference;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.utility.editor.ConceptEditor;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import lombok.RequiredArgsConstructor;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The pre-save check of a rename: the IRI the proposed name would give, and what in ISMD and NKD names the IRIs it
 * would take away. Same IRI derivation as the save ({@code renamedIri}), same queries as the after-commit check.
 * Writes nothing.
 */
@Component
@RequiredArgsConstructor
public class RenameImpactService {

    private final ConceptMetadataRepository conceptRepository;
    private final OntologyMetadataRepository ontologyRepository;
    private final JenaTDB2Repository jenaTDB2Repository;
    private final RenamedIriReferences renamedIriReferences;

    @Transactional(readOnly = true)
    public RenameImpactDto forConcept(Long conceptId, NameModel names) {
        ConceptMetadataEntity concept = conceptRepository.findById(conceptId)
                .orElseThrow(() -> new ConceptNotFoundException("Pojem s ID " + conceptId + " nebyl nalezen."));
        String graph = concept.getGraphName();
        Model model = jenaTDB2Repository.fetchGraph(graph);
        Resource resource = model.getResource(concept.getConceptIri());
        if (!model.containsResource(resource)) {
            throw new RdfDataMissingException("Pojem " + concept.getConceptIri()
                    + " je evidován, ale jeho data v úložišti RDF chybí.");
        }
        String newIri = ConceptEditor.renamedIri(resource, graph, names.getName());
        if (newIri.equals(concept.getConceptIri())) {
            return unchanged(newIri);
        }
        return impact(concept.getConceptIri(), newIri, 0, List.of(concept.getConceptIri()), Set.of(graph));
    }

    @Transactional(readOnly = true)
    public RenameImpactDto forVocabulary(Long ontologyId, NameModel names) {
        OntologyMetadataEntity vocabulary = ontologyRepository.findById(ontologyId)
                .orElseThrow(() -> new OntologyNotFoundException("Slovník s ID " + ontologyId + " nebyl nalezen."));
        String oldIri = vocabulary.getGraphName();
        Resource resource = jenaTDB2Repository.fetchMetadataProperties(oldIri).getResource(oldIri);
        if (!resource.listProperties().hasNext()) {
            throw new RdfDataMissingException("Slovník " + oldIri + " je evidován, ale jeho data v úložišti RDF chybí.");
        }
        String newIri = OntologyEditor.renamedIri(resource, names.getName());
        if (newIri.equals(oldIri)) {
            return unchanged(newIri);
        }
        List<String> moved = new ArrayList<>();
        moved.add(oldIri);
        conceptRepository.findByOntologyMetadataId(ontologyId).forEach(concept ->
                VocabularyRenameRows.movedIri(concept, oldIri, newIri).ifPresent(iri -> moved.add(concept.getConceptIri())));
        return impact(oldIri, newIri, moved.size() - 1, moved, Set.of(oldIri, newIri));
    }

    private static RenameImpactDto unchanged(String iri) {
        return new RenameImpactDto(false, iri, iri, 0, List.of(), 0, true);
    }

    private RenameImpactDto impact(String oldIri, String newIri, int movedConcepts, Collection<String> oldIris,
                                   Set<String> ownGraphs) {
        RenamedIriReferences.Findings found = renamedIriReferences.find(oldIris, ownGraphs);
        if (found.ismdFailure() != null) {
            throw new OntologyProcessingException("Odkazy z jiných slovníků se nepodařilo ověřit.");
        }
        Map<String, Long> perGraph = found.ismd().stream().collect(Collectors.groupingBy(IriReference::graph,
                Collectors.mapping(IriReference::referrer, Collectors.collectingAndThen(Collectors.toSet(),
                        referrers -> (long) referrers.size()))));
        List<RenameImpactDto.ReferencingVocabularyDto> ismd = referencingVocabularies(perGraph);
        int nkd = (int) found.nkd().stream().map(IriReference::referrer).distinct().count();
        return new RenameImpactDto(true, oldIri, newIri, movedConcepts, ismd, nkd, found.nkdAnswered());
    }

    private List<RenameImpactDto.ReferencingVocabularyDto> referencingVocabularies(Map<String, Long> perGraph) {
        if (perGraph.isEmpty()) {
            return List.of();
        }
        List<String> graphs = List.copyOf(perGraph.keySet());
        Map<String, OntologyMetadataEntity> rows = ontologyRepository.findAllByGraphNameIn(graphs).stream()
                .collect(Collectors.toMap(OntologyMetadataEntity::getGraphName, Function.identity(), (a, b) -> a));
        Model metadata = jenaTDB2Repository.fetchMetadataProperties(graphs);
        return graphs.stream()
                .map(graph -> {
                    OntologyMetadataEntity row = rows.get(graph);
                    return new RenameImpactDto.ReferencingVocabularyDto(
                            row == null ? null : row.getId(),
                            row == null ? null : row.getSlug(),
                            graph,
                            RenamedReferencesReader.name(metadata.getResource(graph)),
                            perGraph.get(graph).intValue());
                })
                .sorted(Comparator.comparing(RenameImpactDto.ReferencingVocabularyDto::references).reversed()
                        .thenComparing(RenameImpactDto.ReferencingVocabularyDto::graphName))
                .toList();
    }
}
