# Search Feature — Architecture Document

## 1. Context & Motivation

The ISMD Tool has one unified search endpoint, `GET /api/search`, that:

- Queries the **external NKD** (Virtuoso SPARQL endpoint)
- Queries **local ISMD** resources (PostgreSQL metadata + Apache Fuseki TDB2 RDF triple store)
- Enforces access control: anonymous users search NKD only (no ISMD drafts or working copies); authenticated users search both

### Scale assumptions

- **NKD**: Low tens of thousands of resources currently. Design target: **~100k records** (one order of magnitude headroom).
- **ISMD local**: Hundreds to low thousands of user-created resources.
- Performance target: Search response under **2 seconds** at design-target scale.

---

## 2. High-Level Architecture

```
                                    ┌─────────────────────────────┐
                                    │         Frontend            │
                                    │   GET /api/search?q=...     │
                                    └─────────────┬───────────────┘
                                                  │
                                                  ▼
                              ┌────────────────────────────────────────┐
                              │          SecurityFilterChain           │
                              │            @Order(0)                   │
                              │                                        │
                              │  • Matches /api/search/**              │
                              │  • permitAll() — no auth required      │
                              │  • JWT processed IF present            │
                              │  • Anonymous requests pass through     │
                              └─────────────┬──────────────────────────┘
                                            │
                                            ▼
                              ┌────────────────────────────────────────┐
                              │         SearchController               │
                              │                                        │
                              │  @GetMapping("/api/search")            │
                              │  SecurityUser = null (anon) or filled  │
                              │                                        │
                              │  Validates input (q >= 3 chars, etc.)  │
                              │  Delegates to SearchService            │
                              └─────────────┬──────────────────────────┘
                                            │
                                            ▼
                              ┌────────────────────────────────────────┐
                              │         SearchServiceImpl              │
                              │         (Orchestrator)                 │
                              │                                        │
                              │  1. Determine sources based on auth    │
                              │  2. Dispatch providers in PARALLEL     │
                              │  3. Apply per-source timeout           │
                              │  4. Merge results + source statuses    │
                              │  5. Return SearchResponseDto           │
                              └──────┬──────────────┬──────────────────┘
                                     │              │
                       ┌─────────────┘              └──────────────┐
                       ▼                                           ▼
       ┌───────────────────────────┐           ┌───────────────────────────┐
       │     NkdSearchProvider     │           │    IsmdSearchProvider     │
       │                           │           │                           │
       │  Virtuoso SPARQL endpoint │           │  PostgreSQL + Fuseki      │
       │  bif:contains full-text   │           │  PG-first, Fuseki-enrich  │
       │  SELECT queries           │           │                           │
       └───────────┬───────────────┘           └─────┬──────────┬──────────┘
                   │                                 │          │
                   ▼                                 ▼          ▼
       ┌───────────────────────┐       ┌──────────────┐  ┌──────────────┐
       │   NKD Virtuoso        │       │  PostgreSQL  │  │ Apache Fuseki│
       │   SPARQL Endpoint     │       │  (metadata)  │  │ TDB2 (RDF)   │
       │                       │       │              │  │              │
       │ oha02.dia.gov.cz/     │       │ ontologies   │  │ Named graphs │
       │   vsparql | sparql    │       │ concepts     │  │ Labels, desc │
       └───────────────────────┘       └──────────────┘  └──────────────┘
```

---

## 3. Request Flow — Anonymous User

```
  Anonymous User                    Backend
  ─────────────                    ───────
       │
       │  GET /api/search?q=osoba
       │  (no Authorization header)
       │─────────────────────────────────►│
       │                                  │
       │                   SecurityFilterChain @Order(0)
       │                   ─ JWT not present → SecurityUser = null
       │                                  │
       │                     SearchController
       │                   ─ validates q, limit, offset
       │                                  │
       │                     SearchServiceImpl.resolveSource
       │                   ─ source=ISMD, ALL or UNPUBLISHED → 401
       │                   ─ Source: NKD only (forced)
       │                   ─ ISMD: SKIPPED
       │                                  │
       │                          ┌───────┴───────┐
       │                          ▼               │
       │                   NkdSearchProvider      │
       │                   ─ SPARQL SELECT        │
       │                   ─ bif:contains         │
       │                   ─ timeout: 10s         │
       │                          │               │
       │                          ▼               │
       │                   ┌─────────────┐        │
       │                   │NKD Virtuoso │        │
       │                   └─────────────┘        │
       │                          │               │
       │                          ▼               │
       │                   SearchResponseDto
       │                   ─ results: [NKD items]
       │                   ─ sourceStatuses:
       │                     NKD=OK, ISMD=SKIPPED
       │◄─────────────────────────────────│
       │
       │  200 OK
       │  ApiResponseDto<SearchResponseDto>
```

---

## 4. Request Flow — Authenticated User

```
  Logged-in User                    Backend
  ──────────────                   ───────
       │
       │  GET /api/search?q=osoba&type=CONCEPT
       │  Authorization: Bearer <JWT>
       │──────────────────────────────────►│
       │                                   │
       │                    SecurityFilterChain @Order(0)
       │                    ─ JWT present → decode → SecurityUser(userId, roles)
       │                                   │
       │                      SearchController
       │                    ─ isAuthenticated = true
       │                    ─ userId extracted from SecurityUser
       │                                   │
       │                      SearchServiceImpl
       │                    ─ Source: ALL (default)
       │                    ─ Dispatch BOTH providers in parallel
       │                                   │
       │                 ┌─────────────────┴─────────────────┐
       │                 ▼                                   ▼
       │          NkdSearchProvider                  IsmdSearchProvider
       │          ─ SPARQL SELECT                    ─ PG text search
       │          ─ bif:contains                     ─ Fuseki label enrichment
       │          ─ concept filters                  ─ all local ISMD rows
       │                 │                                   │
       │                 ▼                                   ▼
       │          ┌────────────┐               ┌──────────┐ ┌────────┐
       │          │NKD Virtuoso│               │PostgreSQL│ │ Fuseki │
       │          └────────────┘               └──────────┘ └────────┘
       │                 │                                   │
       │                 └─────────────┬─────────────────────┘
       │                               ▼
       │                    Merge results (NKD + ISMD)
       │                    Build SearchResponseDto
       │                    ─ results: [NKD items + ISMD items]
       │                    ─ sourceStatuses: NKD=OK, ISMD=OK
       │◄──────────────────────────────────│
       │
       │  200 OK
       │  ApiResponseDto<SearchResponseDto>
```

---

## 5. Component Diagram

```
┌──────────────────────────────────────────────────────────────────────────────┐
│                              ISMD Tool Backend                               │
│                                                                              │
│  ┌─────────────────────────────────────────────────────────────────────────┐ │
│  │                          CONTROLLER LAYER                               │ │
│  │                                                                         │ │
│  │  ┌─────────────────────┐                                                │ │
│  │  │  SearchController   │  GET /api/search                               │ │
│  │  │                     │  Params: q, type, source, limit, offset,       │ │
│  │  │                     │          lang, ontologyIri, relationTypes      │ │
│  │  │                     │  Auth: Optional (SecurityUser nullable)        │ │
│  │  └────────┬────────────┘                                                │ │
│  └───────────┼─────────────────────────────────────────────────────────────┘ │
│              │                                                               │
│  ┌───────────┼─────────────────────────────────────────────────────────────┐ │
│  │           │              SERVICE LAYER                                  │ │
│  │           ▼                                                             │ │
│  │  ┌─────────────────────┐                                                │ │
│  │  │  SearchServiceImpl  │  Orchestrator                                  │ │
│  │  │                     │  • Determines sources from auth state          │ │
│  │  │                     │  • Parallel dispatch via CompletableFuture     │ │
│  │  │                     │  • Per-source timeout + error isolation        │ │
│  │  │                     │  • Merges results into SearchResponseDto       │ │
│  │  └──────┬─────┬────────┘                                                │ │
│  │         │     │                                                         │ │
│  │    ┌────┘     └─────────────────┐                                       │ │
│  │    ▼                            ▼                                       │ │
│  │  ┌───────────────────┐  ┌───────────────────────┐                       │ │
│  │  │ NkdSearchProvider │  │ IsmdSearchProvider    │                       │ │
│  │  │                   │  │                       │                       │ │
│  │  │ • Builds SPARQL   │  │ • Queries PG repos    │                       │ │
│  │  │   with bif:cont.  │  │ • Enriches via Fuseki │                       │ │
│  │  │ • Executes SELECT │  │ • Applies visibility  │                       │ │
│  │  │ • Maps to DTOs    │  │ • Maps to DTOs        │                       │ │
│  │  └────────┬──────────┘  └───┬──────────┬────────┘                       │ │
│  └───────────┼─────────────────┼──────────┼────────────────────────────────┘ │
│              │                 │          │                                  │
│  ┌───────────┼─────────────────┼──────────┼────────────────────────────────┐ │
│  │           │          DATA ACCESS LAYER │                                │ │
│  │           │                 │          │                                │ │
│  │           │    ┌────────────┘          │                                │ │
│  │           │    │                       │                                │ │
│  │           │    ▼                       ▼                                │ │
│  │           │  ┌──────────────┐  ┌──────────────────┐                     │ │
│  │           │  │ OntologyMeta │  │ JenaTDB2         │                     │ │
│  │           │  │  Repository  │  │   Repository     │                     │ │
│  │           │  │ + searchBy() │  │ + fetchConcept   │                     │ │
│  │           │  ├──────────────┤  │   Labels()       │                     │ │
│  │           │  │ ConceptMeta  │  │ + fetchMetadata  │                     │ │
│  │           │  │  Repository  │  │   Properties()   │                     │ │
│  │           │  │ + searchBy() │  │   (existing)     │                     │ │
│  │           │  └──────┬───────┘  └────────┬─────────┘                     │ │
│  └───────────┼─────────┼───────────────────┼───────────────────────────────┘ │
│              │         │                   │                                 │
└──────────────┼─────────┼───────────────────┼─────────────────────────────────┘
               │         │                   │
               ▼         ▼                   ▼
      ┌──────────────┐ ┌──────────┐  ┌────────────────┐
      │NKD Virtuoso  │ │PostgreSQL│  │ Apache Fuseki  │
      │SPARQL Endpt. │ │          │  │ TDB2           │
      │              │ │ontologies│  │                │
      │Full-text idx │ │concepts  │  │ Named graphs   │
      │bif:contains  │ │(metadata)│  │ (RDF triples)  │
      └──────────────┘ └──────────┘  └────────────────┘
       EXTERNAL          INTERNAL      INTERNAL
       (read-only)       (read)        (read)
```

---

## 6. Security Filter Chain Architecture

```
  Incoming HTTP Request
         │
         ▼
  ┌──────────────────────────────────────────┐
  │  @Order(0) — Search Filter Chain  [NEW]  │
  │  securityMatcher: /api/search/**         │
  │                                          │
  │  • permitAll()                           │
  │  • oauth2ResourceServer (optional JWT)   │
  │  • Custom entryPoint (no 401 on anon;    │
  │    invalid Bearer token → 401)           │
  │  • Anon + source≠NKD → 401 (service)     │
  │                                          │
  │  Result: SecurityUser filled OR null     │
  ├──────────────────────────────────────────┤
  │  /api/search/**, /api/ontology/concepts? │
  │  YES → process here, STOP                │
  │  NO  → pass to next chain ↓              │
  └──────────────┬───────────────────────────┘
                 │
                 ▼
  ┌──────────────────────────────────────────┐
  │  @Order(1) — Public Filter Chain         │
  │  securityMatcher: PUBLIC_PATHS — exact   │
  │  paths, e.g.                             │
  │    /actuator/health, /actuator/info      │
  │    /api/nkd/ontology/list, …/detail, …   │
  │    /api/nkod/dataset/all, …              │
  │    /api/rpp/agenda/search, …             │
  │    /api/eli/law/content, /api/eli/resolve│
  │    /api/codelist/**                      │
  │    /v3/api-docs/**, /swagger-ui/**       │
  │  (no ISMD-local reads: every ISMD        │
  │   vocabulary is a draft or working copy) │
  │                                          │
  │  • permitAll(), no JWT processing        │
  ├──────────────────────────────────────────┤
  │  Match? YES → process, STOP              │
  │         NO  → pass to next chain ↓       │
  └──────────────┬───────────────────────────┘
                 │
                 ▼
  ┌──────────────────────────────────────────┐
  │  @Order(2) — Authenticated Filter Chain  │
  │  Catches all remaining requests          │
  │                                          │
  │  • Explicit endpoint matchers            │
  │  • oauth2Login + oauth2ResourceServer    │
  │  • anyRequest().denyAll()                │
  │                                          │
  │  Missing JWT → 401 Unauthorized          │
  └──────────────────────────────────────────┘
```

---

## 7. NKD Search — SPARQL Query Strategy

### Searchable Fields

| Resource Type | Searched Fields | Virtuoso Syntax |
|---------------|----------------|-----------------|
| **Ontology** | `skos:prefLabel`, `dcterms:title`, `dcterms:description` | `?field bif:contains '"term*"'` |
| **Concept** | `skos:prefLabel`, `skos:altLabel`, `dcterms:description`, `skos:definition` | `?field bif:contains '"term*"'` |

### Concept Filter Mapping

```
  User request:                        SPARQL clause appended:
  ────────────                         ──────────────────────

  ontologyIri=<iri1>,<iri2>     →     VALUES ?ontology { <iri1> <iri2> }

  relationTypes=SUBCLASS        →     FILTER EXISTS { ?resource rdfs:subClassOf ?x }
  relationTypes=SUPERCLASS      →     FILTER EXISTS { ?x rdfs:subClassOf ?resource }
  relationTypes=EXACT_MATCH     →     FILTER EXISTS { ?resource skos:exactMatch ?x }
  relationTypes=PROPERTY_OF     →     FILTER EXISTS { ?resource rdfs:domain ?x }
  relationTypes=RELATIONSHIP_OF →     FILTER EXISTS { ?resource rdfs:range ?x }

  Multiple relation types combined with OR:
  relationTypes=SUBCLASS,EXACT_MATCH
    →  FILTER(
         EXISTS { ?resource rdfs:subClassOf ?x }
         || EXISTS { ?resource skos:exactMatch ?x }
       )
```

### Query Builder Pattern

```
  NKDSPARQLSearchQuery
  ├── buildOntologyIriListQuery()
  │     → every owl:Ontology IRI (stage 1 of the ontology search)
  │
  ├── buildOntologySearchQuery(searchTerm, lang, limit, offset, candidateIris)
  │   buildOntologySearchCountQuery(searchTerm, candidateIris)
  │     → bif:contains on prefLabel/title/description,
  │       restricted by VALUES ?resource { candidateIris }
  │
  └── buildConceptSearchQuery(searchTerm, lang, limit, offset,
                              ontologyIris?, relationTypes?, roleFilter?)
        → bif:contains on prefLabel/altLabel/description/definition
        → Dynamic FILTER clauses for ontology, relation and role filters
        → role markers ?roleTrida/?roleVlastnost/?roleVztah projected
          in the OUTER query → SearchResultDto.conceptType
```

**Ontology search is two-stage.** Virtuoso 07.20.3242 cannot evaluate `?r a owl:Ontology`
joined with a multi-way `bif:contains` UNION (upstream issue #960): it returns 0 rows or a
cartesian product. `NkdSearchProvider` fetches the ontology IRI list first and passes it to the
page and count queries as `VALUES ?resource { … }`.

**Short words carry no wildcard.** Virtuoso rejects a trailing `*` on words shorter than
4 characters (FT370), so such words are matched whole (`MIN_WILDCARD_WORD_LENGTH = 4`).

**Injection safety.** Queries are text blocks filled with `String.formatted`; the search term
is reduced to letters, marks and digits (`NON_WORD` → space) before it becomes the
`bif:contains` phrase, `lang` is sanitised, and filter IRIs are validated.

---

## 8. ISMD Local Search — Dual-Store Strategy

### Parallel dual-store search: PG + Fuseki, merge in Java

For concepts both stores are queried in parallel. PostgreSQL searches concepts by
`concept_name` OR `slug` and ontologies by `slug`; Fuseki searches the Jena text (Lucene) index
over `skos:prefLabel`, `skos:altLabel`, `dcterms:description` and `skos:definition`. Results are
merged and deduplicated in Java by IRI. This ensures full recall — matches on alt names or
descriptions are never silently dropped.

**Visibility.** ISMD search is reachable only by authenticated users
(`SearchServiceImpl.resolveSource`), and every authenticated user sees every local ISMD
ontology and concept — published rows, drafts and working copies of all users. There is no
per-user filter. `source=UNPUBLISHED` ("rozpracovaný") returns the same local row set, reported
under its own `sourceStatuses` key; draft state is expressed by ordering (drafts first), not by
excluding rows, because a working copy stays `is_published = true` until a concept is edited.

#### PostgreSQL text search — accent-insensitive

PG queries use the `unaccent()` extension for accent-insensitive matching on Czech text:

```sql
WHERE (ismd_schema.unaccent(c.concept_name) ILIKE ismd_schema.unaccent(CONCAT('%', :query, '%'))
       OR ismd_schema.unaccent(c.slug) ILIKE ismd_schema.unaccent(CONCAT('%', :query, '%')))
  AND (:hasGraphFilter = false OR c.graph_name IN (:graphNames))
  AND (:hasTypeFilter = false OR c.concept_type = :conceptType)
ORDER BY c.is_published NULLS FIRST, c.updated_at DESC NULLS LAST, c.id
```

Requires a one-time Liquibase migration to enable the extension:
```sql
CREATE EXTENSION IF NOT EXISTS unaccent;
```

**Why `unaccent()` over `pg_trgm`:**
- `unaccent()` + `ILIKE` is simple, requires no index changes, and handles the primary
  pain point (diacritics: "cestina" matches "čeština", "osoba" matches "Osoba").
- `pg_trgm` adds fuzzy/similarity matching and GIN-indexed performance, but is overkill
  for ISMD's low-thousands dataset. Upgrade path if ISMD grows: add `pg_trgm` GIN index
  on `concept_name` and switch to `similarity()` or `%` operator.

```
  IsmdSearchProvider.search(query, userId, filters)
         │
         ├──────────────────────────────────────────────────┐
         │                                                  │
         ▼                                                  ▼
  PG TEXT SEARCH (parallel)                    FUSEKI SPARQL TEXT SEARCH (parallel)
  ─────────────────────────                    ────────────────────────────────────
  ┌──────────────────────────────┐    ┌──────────────────────────────────────────┐
  │  OntologyMetadataRepository  │    │  JenaTDB2Repository — SPARQL text search │
  │  .searchByText(q)            │    │                                          │
  │                              │    │  Search the visible named graphs:        │
  │  WHERE unaccent(slug)        │    │  • skos:prefLabel                        │
  │    ILIKE unaccent('%query%') │    │  • skos:altLabel                         │
  │  ORDER BY is_published       │    │  • dcterms:description                   │
  │    NULLS FIRST, updated_at   │    │  • skos:definition                       │
  └──────────────┬───────────────┘    │                                          │
                 │                    │  text:query (… 'term*') — Lucene index   │
  ┌──────────────────────────────┐    │  + scope via VisibleGraphResolver        │
  │  ConceptMetadataRepository   │    └───────────────┬──────────────────────────┘
  │  .searchByText(q, graphs,    │                    │
  │                conceptType)  │                    ▼
  │                              │    ┌──────────────────────────────────────────┐
  │  WHERE unaccent(conceptName) │    │  Cross-reference with PG metadata        │
  │    ILIKE unaccent('%query%') │    │  • Look up slug, isPublished,            │
  │  OR unaccent(slug) ILIKE …   │    │    conceptType by conceptIri / graphName │
  │  AND graph_name IN (:iris)   │    │                                          │
  │    [optional]                │    │                                          │
  │  AND concept_type [optional] │    └──────────────┬───────────────────────────┘
  └──────────────┬───────────────┘                   │
                 │                                   │
                 └──────────────┬────────────────────┘
                                │
                                ▼
                 MERGE + DEDUP (by IRI)
                 ──────────────────────
  ┌──────────────────────────────────────────────────────┐
  │  LinkedHashMap<String, SearchResultDto> (keyed by    │
  │  IRI, preserves insertion order)                     │
  │                                                      │
  │  For each result from PG and Fuseki:                 │
  │    if IRI already in map:                            │
  │      overwrite non-null fields (last write wins)     │
  │    else:                                             │
  │      add new entry                                   │
  │                                                      │
  │  PG provides: slug, conceptType, isPublished         │
  │  Fuseki provides: label, altName, description, def.  │
  │  Merge priority: last write wins for conflicts       │
  │  (in practice conflicts should not occur — PG name   │
  │   matches RDF prefLabel via create/edit workflow)    │
  └──────────────────────────────────────────────────────┘
                                │
                                ▼
  ┌──────────────────────────────────────────────────────┐
  │  Fuseki RDF enrichment (for ALL merged results)      │
  │                                                      │
  │  Ontology results → fetchMetadataProperties(graphs)  │  (existing)
  │    → skos:prefLabel, dcterms:description             │
  │                                                      │
  │  Concept results  → fetchConceptLabels(iris)         │  (new)
  │    → skos:prefLabel, skos:altLabel,                  │
  │      dcterms:description, skos:definition            │
  └──────────────────────────────────────────────────────┘
         │
         │  RELATION TYPE FILTER (if relationTypes param set)
         │  ─────────────────────────────────────────────
         ▼
  ┌────────────────────────────────────────────────────────────────┐
  │  JenaTDB2Repository — batched SELECT query                     │
  │                                                                │
  │  Single round-trip for all concept IRIs:                       │
  │                                                                │
  │  SELECT ?concept WHERE {                                       │
  │    VALUES ?concept { <iri1> <iri2> ... }                       │
  │    GRAPH ?g {                                                  │
  │      { ?concept rdfs:subClassOf ?x }      # SUBCLASS           │
  │      UNION { ?x rdfs:subClassOf ?concept } # SUPERCLASS        │
  │      UNION { ?concept skos:exactMatch ?x } # EXACT_MATCH       │
  │      UNION { ?concept rdfs:domain ?x }    # PROPERTY_OF        │
  │      UNION { ?concept rdfs:range ?x }     # RELATIONSHIP_OF    │
  │    }                                                           │
  │  }                                                             │
  │                                                                │
  │  Build UNION branches only for requested types.                │
  │  Multiple types → OR logic (keep if ANY matches).              │
  │  Remove concepts not in result set.                            │
  │  Capped at LIMIT (max 100 concepts to check).                  │
  └────────────────────────────────────────────────────────────────┘
```

**Ordering and pagination.** After the merge and the `type` filter, `IsmdSearchProvider`
sorts the whole result set by a total order (`RESULT_ORDER`): drafts before published,
ontologies before concepts, most recently modified first, then IRI — and only then slices
`offset`/`limit` in memory. The IRI tiebreak keeps pages from repeating or skipping rows.

**Graceful degradation:** If Fuseki is unreachable, return PG-only results with
`conceptName` as label and no description. The response `sourceStatuses`
will report `ISMD` as `DEGRADED` (not `OK`).

#### Note: PG ontology search matches `slug` only — accepted limitation

`OntologyMetadataRepository.searchByText` matches on `slug` alone
(`unaccent(o.slug) ILIKE unaccent('%query%')`). Ontology *labels* live only in
RDF and are reachable solely through the Fuseki branch — there is no label
column to match on. A query hitting an ontology's label but not its slug
therefore returns no PG row. Because the slug is hyphenated where the label has
spaces, this is most visible with multi-word queries: `q=qa test` misses slug
`test-slovnik`, whereas single-token `q=škol` matches `…-vysokých-škol` as a
plain substring and looks healthy.

**This is deliberate and should not be "fixed" by adding label matching to the
PG query.** A Fuseki outage takes down concept/ontology *detail* reads as well,
so a PG-only label match would return rows the user cannot open. Fewer results
under `DEGRADED` is preferable to links that 500 on click.

The consequence to guard against is on the *enrichment* side, not the matching
side: a Fuseki-sourced ontology row carries no `id`, `slug`, or `isPublished`,
and a null slug makes the FE build a `/dictionary/null` link.
`IsmdSearchProvider.backfillPgFieldsForOntologyRows` repairs those rows from PG
and runs **after the dedup merge**, so it covers every branch that can emit an
ontology row — both the `type=ONTOLOGY` path and the unfiltered (`type == null`)
path. The concept-side backfill cannot stand in for it: that one resolves IRIs
against `concept_metadata`, which holds no row for an ontology.

### Deduplication strategy

Dedup runs at two levels.

**Within a provider — by IRI.** Both NKD SPARQL UNION queries and ISMD PG+Fuseki searches
can produce multiple rows for the same resource (e.g., matched on both prefLabel and
altLabel, or found in both PG and Fuseki). `NkdSearchProvider` and `IsmdSearchProvider`
merge them in Java (`SearchResultMerge.mergeNonNullFields`):

```
  Raw results from SPARQL / PG+Fuseki
         │
         ▼
  ┌──────────────────────────────────────────────────────┐
  │  LinkedHashMap<String, SearchResultDto>              │
  │  (keyed by IRI, preserves insertion order)           │
  │                                                      │
  │  For each raw row:                                   │
  │    if IRI already in map:                            │
  │      overwrite non-null fields (last write wins)     │
  │    else:                                             │
  │      add new entry                                   │
  │                                                      │
  │  Merge precedence: LAST WRITE WINS.                  │
  │  In practice, PG conceptName and RDF prefLabel       │
  │  should always match (enforced by create/edit flow). │
  │  If they diverge, the last-processed value is kept.  │
  │                                                      │
  │  Result: one SearchResultDto per unique IRI          │
  └──────────────────────────────────────────────────────┘
```

**Across sources — by (source, IRI).** `SearchServiceImpl` merges the NKD and ISMD lists keyed
on `(source, iri)`, first occurrence wins. An ISMD working copy of a published NKD vocabulary
carries the NKD IRI verbatim; it is a distinct resource (different editable state and concept
counts), so both rows are returned and the `source` field tells them apart.

---

## 9. Error Handling & Resilience

```
  SearchServiceImpl
         │
         ├── CompletableFuture: NkdSearchProvider.search()
         │     timeout search.source-timeout-ms (10s) ← matches nkd.sparql.timeout
         │     .handle() → SearchSourceStatus(TIMEOUT | ERROR)
         │
         ├── CompletableFuture: IsmdSearchProvider.search()
         │     timeout search.source-timeout-ms (10s)
         │     .handle() → SearchSourceStatus(TIMEOUT | ERROR)
         │
         └── Merge whatever succeeded
               │
               ▼
         SearchResponseDto
         ├── results: [items from successful sources]
         └── sourceStatuses:
               ├── NKD:  OK | TIMEOUT | ERROR | SKIPPED
               └── ISMD / UNPUBLISHED: OK | DEGRADED | TIMEOUT | ERROR | SKIPPED

  Degradation scenarios:
  ┌─────────────────────┬──────────────┬──────────┬──────────────────────────┐
  │ Scenario            │ HTTP Status  │ Results  │ sourceStatuses           │
  ├─────────────────────┼──────────────┼──────────┼──────────────────────────┤
  │ Both OK             │ 200          │ NKD+ISMD │ NKD=OK, ISMD=OK          │
  │ NKD timeout (anon)  │ 200          │ empty    │ NKD=TIMEOUT              │
  │ NKD timeout (auth)  │ 200          │ ISMD     │ NKD=TIMEOUT, ISMD=OK     │
  │ Fuseki down (auth)  │ 200          │ NKD+PG   │ NKD=OK, ISMD=DEGRADED    │
  │ Both fail (auth)    │ 200          │ empty    │ NKD=ERROR, ISMD=ERROR    │
  │ Anon, NKD not conf. │ 200          │ empty    │ NKD=OK (0 results)       │
  │ Anon, source≠NKD    │ 401          │ —        │ —                        │
  └─────────────────────┴──────────────┴──────────┴──────────────────────────┘

  DEGRADED: ISMD returns PG-only results (Fuseki unreachable).
            Labels use conceptName from PG; no descriptions/definitions.
            Status message explains partial results.
```

---

## 10. Response Schema

```json
{
  "data": {
    "results": [
      {
        "iri": "https://slovnik.gov.cz/datovy/osoby/pojem/osoba",
        "slug": null,
        "label": "Osoba",
        "labelLang": "cs",
        "altName": "Fyzicka osoba",
        "description": "Fyzicka nebo pravnicka osoba...",
        "definition": "Entita, ktera...",
        "type": "CONCEPT",
        "source": "NKD",
        "conceptType": "TRIDA",
        "ontologyIri": "https://slovnik.gov.cz/datovy/osoby",
        "isPublished": null
      },
      {
        "iri": "https://example.org/ontology/1#osoba",
        "slug": "muj-slovnik-osoba",
        "label": "Osoba",
        "labelLang": "cs",
        "altName": null,
        "description": "Lokalni pojem...",
        "definition": null,
        "type": "CONCEPT",
        "source": "ISMD",
        "conceptType": "TRIDA",
        "ontologyIri": "https://example.org/ontology/1",
        "isPublished": false
      }
    ],
    "returnedCount": 2,
    "limit": 20,
    "offset": 0,
    "sourceStatuses": {
      "NKD": { "status": "OK", "returnedCount": 1, "totalOntologies": 2, "totalConcepts": 40, "totalDiagrams": null, "message": null },
      "ISMD": { "status": "OK", "returnedCount": 1, "totalOntologies": 1, "totalConcepts": 2, "totalDiagrams": 0, "message": null }
    },
    "totalOntologies": 3,
    "totalConcepts": 42,
    "totalDiagrams": 0
  },
  "message": "Vyhledavani probehlo uspesne.",
  "success": true
}
```

---

## 11. API Contract

```
  GET /api/search

  Query Parameters:
  ┌────────────────┬──────────┬─────────┬──────────────────────────────────┐
  │ Parameter      │ Required │ Default │ Description                      │
  ├────────────────┼──────────┼─────────┼──────────────────────────────────┤
  │ q              │ yes      │ —       │ Search term (min 3 chars,        │
  │                │          │         │ search.min-query-length)         │
  │ type           │ no       │ all     │ ONTOLOGY | CONCEPT | CLASS |     │
  │                │          │         │ PROPERTY | RELATIONSHIP | DIAGRAM│
  │ source         │ no       │ *       │ NKD | ISMD | UNPUBLISHED | ALL   │
  │                │          │         │ * Anon default: NKD              │
  │                │          │         │ * Auth default: ALL              │
  │                │          │         │ * Anon + ISMD/UNPUBLISHED/ALL    │
  │                │          │         │   → 401                          │
  │ limit          │ no       │ 20      │ Max 100 (search.max-limit),      │
  │                │          │         │ per source                       │
  │ offset         │ no       │ 0       │ Pagination offset (per source)   │
  │ lang           │ no       │ cs      │ Preferred label language.        │
  │                │          │         │ Fallback: return best available  │
  │                │          │         │ language if preferred not found. │
  │ ontologyIri    │ no       │ —       │ Comma-separated ontology IRIs    │
  │ relationTypes  │ no       │ —       │ SUBCLASS,SUPERCLASS,EXACT_MATCH, │
  │                │          │         │ PROPERTY_OF,RELATIONSHIP_OF      │
  └────────────────┴──────────┴─────────┴──────────────────────────────────┘
  Responses:
  ┌──────┬───────────────────────────────────────────────────┐
  │ 200  │ Search completed (may have partial results)       │
  │ 400  │ Invalid input (q too short, bad enum)             │
  │ 401  │ Anonymous user requested source≠NKD, or an        │
  │      │ invalid Bearer token was sent                     │
  │ 500  │ Unexpected server error                           │
  └──────┴───────────────────────────────────────────────────┘
```

---

## 12. Design Decisions

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Endpoint count | Single `/api/search` | Frontend doesn't need to know about NKD vs ISMD split |
| NKD text search | Virtuoso `bif:contains` | Full-text indexed, prefix matching with `*` wildcard |
| ISMD search strategy | Parallel PG + Fuseki, merge in Java | Always query both stores to ensure full recall; dedup by IRI within ISMD, by (source, IRI) across sources |
| ISMD text matching | `unaccent()` + `ILIKE` on PG | Handles Czech diacritics (č→c, ř→r) and case. `pg_trgm` deferred — overkill for low thousands |
| ISMD visibility | Every local ISMD row for any authenticated user; none for anonymous | Every ISMD vocabulary is a draft or working copy; the published version lives in NKD |
| Security approach | Dedicated @Order(0) chain, `/api/search/**` | Wildcard path matcher prevents future sub-paths falling to auth chain |
| Anonymous source restriction | `source=ISMD`, `UNPUBLISHED` or `ALL` → 401 | ISMD data requires authentication; NKD is public |
| Parallel execution | CompletableFuture per source | NKD and ISMD don't depend on each other |
| Error isolation | Per-source status with DEGRADED | `DEGRADED` when Fuseki down (PG-only results); distinct from `OK` |
| Relation type filter (ISMD) | Batched SELECT with VALUES + UNION | Single round-trip; no N+1 ASK queries |
| Relation type filter (NKD) | `FILTER EXISTS` in SPARQL | Checks ANY relationship of that type exists |
| Dedup merge precedence | Last write wins, log conflicts | PG name = RDF prefLabel by design (create/edit flow); conflicts are bugs |
| conceptType source | PostgreSQL `concept_type` column | Enum stored in PG; RDF has `rdf:type`/`skos` classes but PG is authoritative |
| Language fallback | Return best available if preferred not found | Prevents empty labels when concept only has e.g. `en` label |
| Diagram filter | **Shipped** — `type=DIAGRAM` | One row per **diagram** (not per ontology), matched on ontology slug OR diagram name. Route on `slug` + `diagramId`, never on the synthetic `iri`. See [`DIAGRAM_LAYER_API.md`](./DIAGRAM_LAYER_API.md) |
| Cross-source pagination | Per-source LIMIT/OFFSET | True cross-source pagination too complex for v1. `returnedCount` + per-source `totalCount` for frontend |
| Rate limiting | WAF per client IP today; backend limiter (Bucket4j) built but not merged | See [RATE_LIMITING_HANDOVER.md](RATE_LIMITING_HANDOVER.md) |

---

## 13. Performance Design (targeting ~100k NKD records)

```
  ┌─────────────────────────────────────────────────────────────────────────┐
  │                     Performance-Critical Decisions                      │
  ├────────────────────────┬────────────────────────────────────────────────┤
  │ Concern                │ Approach                                       │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ NKD text search        │ Virtuoso bif:contains uses full-text index.    │
  │ at 100k records        │ Sub-second even at 100k — this is what the     │
  │                        │ index is built for. FILTER(CONTAINS()) would   │
  │                        │ be O(n) full scan — NOT acceptable at scale.   │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ NKD relation type      │ FILTER EXISTS with rdfs:subClassOf etc.        │
  │ filters at scale       │ Virtuoso handles EXISTS efficiently via        │
  │                        │ indexed triple patterns. Combine multiple      │
  │                        │ types with UNION (not nested FILTERs) for      │
  │                        │ optimizer-friendly execution.                  │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ NKD query timeout      │ 10s hard timeout (matches nkd.sparql.timeout   │
  │                        │ config). At ~100k with bif:contains this       │
  │                        │ should be well under 2s. Timeout is a safety   │
  │                        │ net, not expected to trigger.                  │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ SPARQL result size     │ Server-side LIMIT/OFFSET. Never fetch more     │
  │                        │ than 100 results per source per request.       │
  │                        │ Prevents memory issues on large result sets.   │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ ISMD PG text search    │ unaccent() + ILIKE for accent-insensitive      │
  │                        │ matching. Fine for low thousands. If ISMD      │
  │                        │ grows toward 100k, add pg_trgm GIN index       │
  │                        │ for indexed trigram matching.                  │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ ISMD Fuseki enrichment │ Batch CONSTRUCT with VALUES clause for IRIs.   │
  │                        │ One round-trip regardless of result count.     │
  │                        │ Capped by LIMIT so max ~100 IRIs per batch.    │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ ISMD Fuseki text search│ Jena text (Lucene) index via text:query with   │
  │                        │ a prefix wildcard. Runs in parallel with PG    │
  │                        │ to ensure full recall.                         │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ ISMD relation filter   │ Batched SELECT with VALUES clause for          │
  │                        │ concept IRIs. One round-trip. Capped at        │
  │                        │ LIMIT (max 100 concepts to check).             │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ Parallel execution     │ NKD and ISMD run concurrently via              │
  │                        │ CompletableFuture. Total latency =             │
  │                        │ max(NKD, ISMD), not sum.                       │
  ├────────────────────────┼────────────────────────────────────────────────┤
  │ Min query length       │ 3 chars minimum. Prevents overly broad         │
  │                        │ full-text queries that would scan too many     │
  │                        │ index entries at 100k scale.                   │
  └────────────────────────┴────────────────────────────────────────────────┘
```

### Key principle

The full-text index (`bif:contains`) is the critical scaling lever for NKD. All NKD text
matching MUST go through the index — never fall back to `FILTER(CONTAINS())` on the NKD
side. The `*` wildcard suffix in `bif:contains '"term*"'` enables prefix matching while
staying indexed.

For ISMD, the dataset stays small enough that PG `unaccent()` + `ILIKE` is acceptable;
Fuseki already uses the Jena text index (`text:query`). If ISMD ever approaches NKD-scale, the
upgrade path is a `pg_trgm` GIN index on `concept_name` for indexed trigram matching + fuzzy
search.

### Future scaling note

If NKD grows beyond 100k toward millions, consider:
- Caching frequent NKD search results (short TTL, e.g., 5 min)
- COUNT queries to provide accurate total counts (currently estimated from LIMIT results)
- Faceted search with Virtuoso's aggregate capabilities

---

## 14. No Open Questions

All design decisions resolved. See section 15 for the full list.

---

## 15. Resolved Decisions

| # | Question | Decision |
|---|----------|----------|
| 1 | ISMD alt name / definition search | Always query both PG and Fuseki in parallel, merge + dedup in Java by IRI. Ensures full recall — matches on altLabel, description, definition are never dropped. |
| 2 | Duplicate results (same IRI matched on multiple fields) | Java-side dedup per provider via `LinkedHashMap<IRI, SearchResultDto>`; last non-null write wins for field conflicts (should not occur in practice — PG name matches RDF prefLabel via create/edit flow). Across sources the key is `(source, IRI)`, so an ISMD working copy and its NKD original both appear. |
| 3 | ISMD visibility | Every local ISMD row for any authenticated user; anonymous users get NKD only |
| 4 | NKD production endpoint | Will be configured before deploy |
| 5 | NKD full-text search | Virtuoso `bif:contains` with `*` wildcard prefix matching |
| 6 | Diagram filter | **Shipped** — `type=DIAGRAM`, one row per diagram; `SearchResultDto.diagramId` is the routing key alongside `slug` |
| 7 | Relation type filter semantics | Checks concept has ANY relationship of the specified type(s), not a specific target |
| 8 | ISMD relation type filter | Batched SELECT with VALUES + UNION in Fuseki SPARQL. Single round-trip, no N+1 ASK queries. |
| 9 | Pagination | Infinite scroll. Independent LIMIT/OFFSET per source. `returnedCount` + per-source `totalCount` for frontend. |
| 10 | Anonymous source restriction | Anonymous users can only use `source=NKD` (default). Requesting `source=ISMD`, `UNPUBLISHED` or `ALL` returns 401. |
| 11 | Czech diacritics / case matching | PG uses `unaccent()` + `ILIKE`. Requires `CREATE EXTENSION IF NOT EXISTS unaccent` migration. `pg_trgm` deferred as upgrade path. |
| 12 | conceptType source | PostgreSQL `concept_type` column (enum). RDF has `rdf:type`/`skos` classes and OFN classes but PG is authoritative for search results. |
| 13 | Language fallback | Return best available language if preferred `lang` not found. Prevents empty labels. |
| 14 | Fuseki down status | Report `DEGRADED` (not `OK`) when Fuseki unreachable. PG-only results returned with `conceptName` as label. |
| 15 | NKD timeout alignment | 10s (matches existing `nkd.sparql.timeout` config), not 5s. |
| 16 | Security matcher path | `/api/search/**` wildcard to cover future sub-paths (e.g., `/api/search/suggestions`). |
| 17 | Rate limiting | App Gateway WAF limits every request per client IP. A per-endpoint backend limiter (Bucket4j, covering `/api/search/**`) is built on an unmerged branch; merging and switching it on is the ISMD team's call: [RATE_LIMITING_HANDOVER.md](RATE_LIMITING_HANDOVER.md). |