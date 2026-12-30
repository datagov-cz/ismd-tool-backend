package com.dia.ismdtoolbackend.client;

import com.dia.ismdtoolbackend.config.ExternalSparqlConfig;
import com.dia.ismdtoolbackend.controller.dto.ResolvedConceptDto;
import com.dia.ismdtoolbackend.enums.SearchSource;
import com.dia.ismdtoolbackend.models.OntologyDetailModel;
import com.dia.ismdtoolbackend.query.NKDSPARQLConstructQuery;
import com.dia.ismdtoolbackend.repository.ConceptResolutionProjection;
import com.dia.ismdtoolbackend.repository.IriReference;
import com.dia.ismdtoolbackend.utility.detail.OntologyDetailExtractor;
import com.dia.ismdtoolbackend.utility.security.SparqlIriValidator;
import com.dia.ismdtoolbackend.utility.sparql.HttpSparqlExecutor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.query.ParameterizedSparqlString;
import org.apache.jena.query.QuerySolution;
import org.springframework.cache.annotation.Cacheable;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

@Component
@Slf4j
public class NkdSparqlClient {

    /**
     * Endpoint label used for {@link com.dia.ismdtoolbackend.exception.SparqlEndpointUnavailableException}
     * — surfaces in the global handler's Czech response when NKD is unreachable.
     */
    public static final String NKD_LABEL = "NKD";

    /**
     * Caffeine cache for NKD-published concept/ontology projections used by the deviation
     * checks (concept detail fires one of these per published concept). The cached value is
     * the NKD-published representation, which changes only when NKD republishes — NOT when a
     * local ISMD copy is edited — so local ISMD mutations intentionally do NOT evict this
     * cache; the cache's write TTL ({@code CacheConfig}) is the sole freshness mechanism.
     * Registered/sized in {@code CacheConfig}.
     */
    public static final String PUBLISHED_RESOURCE_CACHE = "nkdPublishedResource";

    private final HttpSparqlExecutor executor;
    private final OntologyDetailExtractor detailExtractor;

    private final NkdPublishedResourceFetcher publishedResourceFetcher;

    public NkdSparqlClient(@Qualifier(ExternalSparqlConfig.NKD_SPARQL_EXECUTOR) HttpSparqlExecutor executor,
                           OntologyDetailExtractor detailExtractor,
                           NkdPublishedResourceFetcher publishedResourceFetcher) {
        this.executor = executor;
        this.detailExtractor = detailExtractor;
        this.publishedResourceFetcher = publishedResourceFetcher;
    }

    @Cacheable(cacheNames = PUBLISHED_RESOURCE_CACHE, key = "'concept:' + #conceptIri")
    public Optional<OntologyDetailModel.ConceptDetailModel> fetchPublishedConcept(String conceptIri) {
        return publishedResourceFetcher.fetchPublishedConceptWithScheme(conceptIri).map(PublishedConcept::detail);
    }

    /** The concept detail with its {@code skos:inScheme} target, cached in the fetcher. */
    public Optional<PublishedConcept> fetchPublishedConceptWithScheme(String conceptIri) {
        return publishedResourceFetcher.fetchPublishedConceptWithScheme(conceptIri);
    }

    /**
     * Batched counterpart to {@link #fetchPublishedConcept}: one CONSTRUCT for every requested IRI,
     * then the same per-concept processing applied to each subject's slice. A concept absent from NKD
     * maps to {@link Optional#empty()}, exactly as the per-IRI path reports it.
     */
    public Map<String, Optional<PublishedConcept>> fetchPublishedConceptsBatched(List<String> conceptIris) {
        List<String> safeIris = conceptIris.stream()
                .filter(SparqlIriValidator::isSafeHttpIri)
                .distinct()
                .toList();
        Map<String, Optional<PublishedConcept>> out = new LinkedHashMap<>();
        conceptIris.forEach(iri -> out.put(iri, Optional.empty()));
        if (safeIris.isEmpty()) {
            return out;
        }

        log.debug("Batched NKD concept fetch for {} IRIs", safeIris.size());
        String query = NKDSPARQLConstructQuery.buildBatchedConstructQuery(safeIris);
        Optional<Model> resultModel = executor.construct(
                "NKD batched concept fetch (" + safeIris.size() + " IRIs)", query);
        if (resultModel.isEmpty()) {
            log.info("No data found for any of the {} batched concepts in NKD", safeIris.size());
            return out;
        }

        Model batched = resultModel.get();
        log.debug("Fetched {} triples from NKD for {} concepts", batched.size(), safeIris.size());
        for (String conceptIri : safeIris) {
            Model slice = sliceForSubject(batched, conceptIri);
            if (slice.isEmpty()) {
                log.debug("No data found for concept in NKD: {}", conceptIri);
                continue;
            }
            out.put(conceptIri, Optional.of(toPublishedConcept(slice, conceptIri)));
        }
        return out;
    }

    /**
     * One CONSTRUCT for {@code conceptIris}, each concept with its detail and raw triples. Empty value: NKD has
     * no such concept. A concept whose triples could not be processed has no entry.
     */
    public Map<String, Optional<PublishedConceptWithRaw>> fetchPublishedConceptsWithRaw(List<String> conceptIris) {
        List<String> safeIris = conceptIris.stream()
                .filter(SparqlIriValidator::isSafeHttpIri)
                .distinct()
                .toList();
        Map<String, Optional<PublishedConceptWithRaw>> out = new LinkedHashMap<>();
        if (safeIris.isEmpty()) {
            return out;
        }
        Model batched = executor.construct("NKD batched concept fetch (" + safeIris.size() + " IRIs)",
                        NKDSPARQLConstructQuery.buildBatchedConstructQuery(safeIris))
                .orElseGet(ModelFactory::createDefaultModel);
        for (String conceptIri : safeIris) {
            Model raw = sliceForSubject(batched, conceptIri);
            if (raw.isEmpty()) {
                out.put(conceptIri, Optional.empty());
                continue;
            }
            try {
                PublishedConcept concept = toPublishedConcept(sliceForSubject(batched, conceptIri), conceptIri);
                out.put(conceptIri, Optional.of(new PublishedConceptWithRaw(concept, raw)));
            } catch (RuntimeException e) {
                log.warn("NKD concept {} could not be processed: {}", conceptIri, e.getMessage());
            }
        }
        return out;
    }

    private PublishedConcept toPublishedConcept(Model slice, String conceptIri) {
        String inSchemeIri = extractInSchemeIri(slice, conceptIri);
        Model processedModel = detailExtractor.applyOFNTransformationsForNkd(slice);
        OntologyDetailModel.ConceptDetailModel conceptDetail = detailExtractor.extractConceptDetail(
                processedModel, conceptIri, OntologyDetailExtractor.iriResolver());
        return new PublishedConcept(conceptDetail, inSchemeIri);
    }

    /**
     * Scheme-scoped counterpart to {@link #fetchPublishedConceptsBatched}: derives every requested
     * concept from the ontology model the caller already fetched, with no further round-trip.
     *
     * <p>{@link NKDSPARQLConstructQuery#buildOntologyConstructQuery} returns every
     * {@code skos:inScheme} member with blank-node expansion, so it is a strict superset of the
     * batched concept CONSTRUCT for that scheme, and the same slice → OFN → extract pipeline yields
     * matching output. Only for concepts of {@code ontologyModel}'s scheme; one absent from the model
     * maps to {@link Optional#empty()}, as the batched path reports it.
     */
    public Map<String, Optional<PublishedConcept>> derivePublishedConceptsFromOntology(
            Model ontologyModel, List<String> conceptIris) {
        Map<String, Optional<PublishedConcept>> out = new LinkedHashMap<>();
        conceptIris.forEach(iri -> out.put(iri, Optional.empty()));
        if (ontologyModel == null || ontologyModel.isEmpty()) {
            return out;
        }
        for (String conceptIri : conceptIris.stream().distinct().toList()) {
            if (!SparqlIriValidator.isSafeHttpIri(conceptIri)) {
                continue;
            }
            Model slice = sliceForSubject(ontologyModel, conceptIri);
            if (slice.isEmpty()) {
                log.debug("Concept not present in NKD ontology model: {}", conceptIri);
                continue;
            }
            out.put(conceptIri, Optional.of(toPublishedConcept(slice, conceptIri)));
        }
        return out;
    }

    /**
     * The triples of one concept out of a batched CONSTRUCT: its own statements plus everything
     * reachable through blank-node objects (the batched query's second UNION branch).
     */
    private static Model sliceForSubject(Model batched, String conceptIri) {
        Model slice = ModelFactory.createDefaultModel();
        slice.setNsPrefixes(batched.getNsPrefixMap());
        Deque<Resource> pending = new ArrayDeque<>();
        Set<Resource> visited = new HashSet<>();
        pending.add(batched.getResource(conceptIri));
        while (!pending.isEmpty()) {
            Resource subject = pending.poll();
            if (!visited.add(subject)) {
                continue;
            }
            StmtIterator stmts = batched.listStatements(subject, null, (RDFNode) null);
            try {
                while (stmts.hasNext()) {
                    Statement stmt = stmts.next();
                    slice.add(stmt);
                    RDFNode object = stmt.getObject();
                    // Only blank objects are expanded; following URI objects would pull in
                    // neighbouring concepts that the single-IRI query never returns.
                    if (object.isAnon()) {
                        pending.add(object.asResource());
                    }
                }
            } finally {
                stmts.close();
            }
        }
        return slice;
    }

    static String extractInSchemeIri(Model rawModel, String conceptIri) {
        Resource concept = rawModel.getResource(conceptIri);
        Property inScheme = rawModel.createProperty("http://www.w3.org/2004/02/skos/core#inScheme");
        StmtIterator stmts = rawModel.listStatements(concept, inScheme, (RDFNode) null);
        try {
            while (stmts.hasNext()) {
                Statement stmt = stmts.next();
                RDFNode object = stmt.getObject();
                if (object.isURIResource()) {
                    return object.asResource().getURI();
                }
            }
        } finally {
            stmts.close();
        }
        return null;
    }

    /**
     * Carrier for concept detail + the skos:inScheme target IRI. Lives at client
     * level so the service layer doesn't need to re-parse the raw NKD model.
     */
    public record PublishedConcept(OntologyDetailModel.ConceptDetailModel detail, String ontologyIri) {}

    /** A published concept with the raw triples a local copy is materialized from. */
    public record PublishedConceptWithRaw(PublishedConcept concept, Model raw) {}

    /**
     * Raw NKD concept model — the same single-concept CONSTRUCT as
     * {@link #fetchPublishedConceptWithScheme} but returned <em>before</em> OFN extraction, for
     * callers that need the source triples themselves (the snapshot materializer, which copies the
     * external concept's RDF into the owner graph).
     *
     * <p>Bounded: {@link NKDSPARQLConstructQuery#buildConstructQuery} pulls only the one concept's
     * triples plus one level of blank-node expansion — never a whole-ontology tree.
     *
     * <p>Lenient: an NKD outage / absent concept degrades to {@link Optional#empty()} rather than
     * throwing, so the best-effort snapshot fetch never rolls back the owning edit.
     */
    public Optional<Model> fetchPublishedConceptRaw(String conceptIri) {
        if (!SparqlIriValidator.isSafeHttpIri(conceptIri)) {
            log.warn("Refusing raw NKD concept fetch for unsafe IRI: {}", conceptIri);
            return Optional.empty();
        }
        log.debug("Fetching raw NKD concept model: {}", conceptIri);
        String query = NKDSPARQLConstructQuery.buildConstructQuery(conceptIri);
        Optional<Model> resultModel =
                executor.constructLenient("NKD raw concept fetch for " + conceptIri, query);
        if (resultModel.isEmpty()) {
            log.info("No data found for concept in NKD (raw): {}", conceptIri);
            return Optional.empty();
        }
        log.debug("Fetched {} raw triples from NKD for concept: {}", resultModel.get().size(), conceptIri);
        return resultModel;
    }

    @Cacheable(cacheNames = PUBLISHED_RESOURCE_CACHE, key = "'ontology:' + #ontologyIri")
    public Optional<OntologyDetailModel> fetchPublishedOntology(String ontologyIri) {
        return publishedResourceFetcher.fetchPublishedOntologyRaw(ontologyIri).map(resultModel -> {
            Model processedModel = detailExtractor.applyOFNTransformationsForNkd(resultModel);
            return detailExtractor.extractOntologyDetail(processedModel,
                    OntologyDetailExtractor.iriResolver());
        });
    }


    /** The raw NKD ontology model, cached in the fetcher. Read-only: it is the shared cached instance. */
    public Optional<Model> fetchPublishedOntologyRaw(String ontologyIri) {
        return publishedResourceFetcher.fetchPublishedOntologyRaw(ontologyIri);
    }

    /**
     * Batched concept-reference resolver against NKD. For each input IRI present
     * on the remote endpoint, returns its {@code skos:inScheme} (ontology IRI)
     * and the scheme's multilingual {@code dcterms:description}. IRIs absent from
     * NKD are absent from the returned map.
     *
     * <p>One CONSTRUCT for the whole batch = one HTTP round-trip. Replaces the
     * naive per-IRI fan-out which would issue N {@link #buildConstructQuery}
     * calls (each pulling 100–300 triples of full concept graph) and serialize
     * on the 4-permit thread pool.
     *
     * <p>Lenient mode: an NKD outage degrades to an empty map rather than
     * failing the whole resolve request.
     */
    /**
     * Display-mode sibling of {@link #fetchConceptResolutions(List)} for IRIs the client named
     * explicitly: resolves a concept even when NKD publishes no {@code skos:inScheme} for it, which
     * is the common case for widely-referenced concepts whose own vocabulary never published the
     * membership triple. Presentational only — see
     * {@code NKDSPARQLConstructQuery.buildDisplayResolutionConstructQuery}.
     */
    public Map<String, ResolvedConceptDto> fetchConceptResolutionsForDisplay(List<String> conceptIris) {
        return fetchResolutions(conceptIris, true);
    }

    public Map<String, ResolvedConceptDto> fetchConceptResolutions(List<String> conceptIris) {
        return fetchResolutions(conceptIris, false);
    }

    private Map<String, ResolvedConceptDto> fetchResolutions(List<String> conceptIris, boolean display) {
        if (conceptIris == null || conceptIris.isEmpty()) {
            return Map.of();
        }
        if (!executor.isConfigured()) {
            log.warn("NKD endpoint not configured, skipping concept resolution batch");
            return Map.of();
        }
        List<String> safeConceptIris = conceptIris.stream()
                .filter(SparqlIriValidator::isSafeHttpIri)
                .toList();
        if (safeConceptIris.size() != conceptIris.size()) {
            log.warn("Dropped {} invalid concept IRI(s) from NKD fetchConceptResolutions",
                    conceptIris.size() - safeConceptIris.size());
        }
        if (safeConceptIris.isEmpty()) {
            return Map.of();
        }

        String query = display
                ? NKDSPARQLConstructQuery.buildDisplayResolutionConstructQuery(safeConceptIris)
                : NKDSPARQLConstructQuery.buildResolutionConstructQuery(safeConceptIris);
        Optional<Model> result = executor.constructLenient(
                "NKD concept resolution batch (" + safeConceptIris.size() + " IRIs)", query);
        if (result.isEmpty()) {
            log.debug("NKD returned no resolutions for {} requested IRI(s)", safeConceptIris.size());
            return Map.of();
        }
        Map<String, ResolvedConceptDto> resolutions = display
                ? ConceptResolutionProjection.projectDisplayResolutions(result.get(), SearchSource.NKD, safeConceptIris)
                : ConceptResolutionProjection.projectResolutions(result.get(), SearchSource.NKD);
        log.debug("Resolved {} of {} requested concept IRI(s) against NKD",
                resolutions.size(), safeConceptIris.size());
        return resolutions;
    }

    /**
     * Returns which of {@code resourceIris} exist as published resources in NKD, in a single batched CONSTRUCT
     * rather than one round-trip per IRI — so wall-time is independent of the batch size.
     * Best-effort: an NKD outage returns an empty list, never an exception; callers that must tell an outage
     * from "none published" use {@link #findPublishedAmong}.
     */
    public List<String> getPublishedResourcesList(List<String> resourceIris) {
        return findPublishedAmong(resourceIris).map(List::copyOf).orElseGet(ArrayList::new);
    }

    /**
     * Which of {@code resourceIris} NKD publishes, or empty when NKD did not answer (endpoint not configured,
     * busy, timed out or failed). An answered check with nothing published is an empty set, not an empty
     * {@link Optional}.
     */
    public Optional<Set<String>> findPublishedAmong(List<String> resourceIris) {
        if (resourceIris == null || resourceIris.isEmpty()) {
            return Optional.of(Set.of());
        }
        if (!executor.isConfigured()) {
            log.warn("NKD SPARQL endpoint not configured, skipping verification");
            return Optional.empty();
        }

        log.debug("Verifying {} resources against NKD", resourceIris.size());
        String label = "NKD publication check for " + resourceIris.size() + " resource(s)";
        String query = NKDSPARQLConstructQuery.buildPublicationCheckQuery(resourceIris);
        Optional<Model> result;
        try {
            result = executor.construct(label, query);
        } catch (RuntimeException e) {
            log.warn("{} failed: {}", label, e.getMessage());
            return Optional.empty();
        }

        // Intersect the requested IRIs with the subjects NKD returned, so the result can only ever
        // confirm IRIs the caller actually asked about.
        Set<String> requested = new HashSet<>(resourceIris);
        Set<String> published = result.map(model -> model.listSubjects().toList().stream()
                        .filter(Resource::isURIResource)
                        .map(Resource::getURI)
                        .filter(requested::contains)
                        .collect(Collectors.toUnmodifiableSet()))
                .orElse(Set.of());

        log.info("Found {} published resources out of {} total resources", published.size(), resourceIris.size());
        return Optional.of(published);
    }

    /**
     * Executes a SPARQL SELECT query against the NKD endpoint.
     * Returns results as a list of maps (variable name → string value).
     */
    public List<Map<String, String>> executeSelect(String sparqlQuery) {
        if (!executor.isConfigured()) {
            log.warn("NKD SPARQL endpoint not configured");
            return List.of();
        }
        log.debug("Executing NKD SELECT query");
        List<Map<String, String>> results = executor.select("NKD generic SELECT", sparqlQuery, rs -> {
            List<Map<String, String>> rows = new ArrayList<>();
            List<String> vars = rs.getResultVars();
            while (rs.hasNext()) {
                QuerySolution sol = rs.next();
                Map<String, String> row = new LinkedHashMap<>();
                for (String var : vars) {
                    RDFNode node = sol.get(var);
                    if (node != null) {
                        row.put(var, node.isResource() ? node.asResource().getURI() : node.asLiteral().getString());
                    }
                }
                rows.add(row);
            }
            return rows;
        });
        log.debug("NKD SELECT returned {} rows", results.size());
        return results;
    }

    /**
     * Triples in NKD that name one of {@code iris} as object from another subject, at most {@code limit};
     * empty when NKD did not answer.
     */
    public Optional<List<IriReference>> findReferencesTo(Collection<String> iris, int limit) {
        List<String> safe = iris.stream().filter(SparqlIriValidator::isSafeHttpIri).distinct().toList();
        if (safe.isEmpty()) {
            return Optional.of(List.of());
        }
        if (!executor.isConfigured()) {
            return Optional.empty();
        }
        ParameterizedSparqlString pss = new ParameterizedSparqlString();
        pss.append("SELECT DISTINCT ?s ?o WHERE { VALUES ?o { ");
        safe.forEach(iri -> {
            pss.appendIri(iri);
            pss.append(" ");
        });
        pss.append("} ?s ?p ?o . FILTER(isIRI(?s) && ?s != ?o) } LIMIT " + limit);
        try {
            return Optional.of(executor.select("NKD references to " + safe.size() + " IRI(s)", pss.toString(), rs -> {
                List<IriReference> references = new ArrayList<>();
                while (rs.hasNext()) {
                    QuerySolution row = rs.next();
                    references.add(new IriReference(null, row.getResource("s").getURI(),
                            row.getResource("o").getURI()));
                }
                return references;
            }));
        } catch (RuntimeException e) {
            log.warn("NKD reference check failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public boolean isEndpointConfigured() {
        return executor.isConfigured();
    }

    /** See {@link HttpSparqlExecutor#probeIfDown()}. */
    public void probeIfDown() {
        executor.probeIfDown();
    }
}
