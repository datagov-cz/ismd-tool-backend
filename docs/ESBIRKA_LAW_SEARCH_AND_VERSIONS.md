# e-Sbírka Law Search & Version Selection — Architecture

## 1. Context & Motivation

The e-Sbírka integration lets an editor attach a Czech legislative source (an ELI-identified
fragment of an act) to an ontology or concept. The user picks a **law**, then a **znění**
(version), then a **fragment**.

Three problems shaped the current design:

1. **Version choice was hard-wired.** `/law/content` always rendered the latest znění. The FE
   received the full version list but had no way to act on a selection.
2. **Search ranked by the wrong thing.** `CONTAINS` on the citation string made `q=49` match
   the *year* of `1/2049` as readily as the *number* of `49/1997`, and a lexical
   `ORDER BY ?citace` then buried the intended law.
3. **A bare number is inherently ambiguous.** Czech acts renumber from 1 every year, so `49`
   identifies ~120 unrelated acts. A flat list ordered newest-first filled its entire window
   with recent years and pushed the wanted law off the page.
---

## 2. Data Sources — two providers

`esbirka.provider` selects the `EsbirkaClient` implementation behind the same `/api/eli/*`
contract:

| Provider | Client | Default in |
|---|---|---|
| `rest` | `EsbirkaRestClient` — e-Sbírka REST API (`esbirka.rest.base-url`, default `https://api.e-sbirka.gov.cz`) | `application.properties`, `-dev`, `-test`, `-production` |
| `sparql` | `EsbirkaSparqlClient` — Virtuoso SPARQL endpoint (`esbirka.sparql.endpoint`) | `application-local.properties`, `docker-compose.yml` |

Local runs default to `sparql` on purpose. e-Sbírka issues one REST API key, for production, and offers
no test environment for the REST API; every deployed environment uses that key and shares its rate
limit. Use `rest` locally only to test the REST client itself, with the key set in `.env`.

Both providers return IRIs in the canonical form
`https://opendata.eselpoint.gov.cz/esel-esb/eli/cz/...` and report a missing law, version or
fragment as an empty result, so the service layer is provider-agnostic. The REST provider needs
an API key (`esbirka.rest.api-key` / `ESBIRKA_API_KEY`, sent as header `esel-api-access-key`);
with a blank key the backend logs a startup WARN and `/api/eli/*` answers 503.

### 2a. REST API (provider `rest`)

| Operation | Upstream call |
|---|---|
| Number search | `POST /rozsirena-vyhledavani` — one call (§7) |
| Name search | `GET /jednoducha-vyhledavani/nabidka` + `POST /rozsirena-vyhledavani` (`NAZEV_PRAVNIHO_AKTU OBSAHUJE`, in-force acts), in parallel; merged by `EsbirkaLawNameRanking` |
| Law lookup | `GET /dokumenty-sbirky/{staleUrl}` |
| Versions | `GET /dokumenty-sbirky/{staleUrl}/historie` |
| Version content | `GET /dokumenty-sbirky/{staleUrl}/fragmenty?cisloStranky=N` — page 0 carries `pocetStranek`, the rest are fetched in parallel |
| `/resolve` | read from the whole cached version — the API has no single-fragment text endpoint |

A **staleUrl** is the ELI path without `/eli/cz` (`/sb/1997/49/2025-11-01`); in a request path
it is one fully percent-encoded segment (`%2Fsb%2F1997%2F49`) — raw slashes 404 (`StaleUrls`).

`latest` on REST marks the newest version whose `typZneni` is in force today (`AKTUALNI`,
`AKTUALNI_NEUCINNE`, `AKTUALNI_CASTECNE_UCINNE`); a repealed law falls back to its newest
version. `BUDOUCI` (published, not yet in force) is never `latest` (`EsbirkaRestMapper.toVersions`).

### 2b. SPARQL data model (provider `sparql`)

Namespace: `https://slovník.gov.cz/datový/sbírka/pojem/` (`sb:` below).
Endpoint: `https://opendata.eselpoint.gov.cz/sparql` (Virtuoso).

#### Three levels, all ELI-IRI addressed

```
právní-akt  (law)          …/esel-esb/eli/cz/{sb|ul0|ul1|sm}/{rok}/{číslo}
   │  sb:má-znění (multi) ─────────────┐
   │  sb:má-poslední-znění (the current one)
   │  sb:má-vyhlášené-znění (original 0000-00-00 shell)
   ▼                                   │
znění-právního-aktu  (version)  …/{rok}/{číslo}/{účinnost-od}
   │  sb:má-fragment-znění (multi, FLAT — every fragment, not just top level)
   ▼
označení-fragmentu-…  (fragment)  …/{version}/dokument/norma/cast_5/…/pism_g
```

#### Predicates by level

| Level | Predicate | Notes |
|---|---|---|
| Law | `citace-právního-aktu` | `"187/2006 Sb."` — **the only display string; no title predicate exists** |
| Law | `číslo-předpisu` | `xsd:string`, typed — see §8 |
| Law | `rok-předpisu` | `xsd:gYear` |
| Law | `patří-do-sbírky` | `sb` / `ul0` / `ul1` / `sm` |
| Law | `má-znění`, `má-poslední-znění`, `má-vyhlášené-znění` | version edges |
| Version | `účinnost-znění-od` / `-do` | `xsd:date` — **the canonical sort key**, not the IRI string |
| Version | `má-typ-znění-právního-aktu` | codelist item, e.g. `KONSOL` |
| Version | `má-fragment-znění` | flat list of every fragment |
| Fragment | `má-předka` | canonical parent edge (no IRI parsing needed) |
| Fragment | `pořadí-fragmentu-…` | hex string, lex-sortable → document order |
| Fragment | `hierarchie-fragmentu-…` | `/2/5/5/4/` ordinal path; first segment = container ordinal |
| Fragment | `citace-označení-fragmentu-…` | ⚠️ **dropped upstream — 0 triples dataset-wide as of 2026-08-24.** Was a pre-formatted `"§ 122 odst. 4 písm. g)"`. Every join on it must stay `OPTIONAL`; the citation is now derived from IRI path segments (`EsbirkaCzechCitationFormatter.buildFragmentCitationFromSegments`). |
| Fragment | `obsahuje-fragment` / `text-fragmentu` | HTML body |
---

## 3. API Surface

| Endpoint | Purpose | Cache |
|---|---|---|
| `GET /api/eli/law/search/grouped` | Matches grouped by číslo + ambiguity signal; accepts `49`, `49/19`, `49/1997` | `esbirkaLawSearch`, 60 min |
| `GET /api/eli/law/versions` | All znění of a law, newest first, `latest` flagged | `esbirkaLawVersions`, 60 min |
| `GET /api/eli/law/content` | Whole znění: header + version list + tree + HTML | `esbirkaLawContent`, 24 h |
| `GET /api/eli/resolve` | ELI URL → display object | `esbirkaFragmentResolution`, 24 h |

The REST provider adds client-side caches under these: `esbirkaVersionContent` (a version's
fragments, all pages, 24 h; splits the `esbirka.cache-budget-mb` weight budget with
`esbirkaLawContent`) and `esbirkaRestVersions` (`historie`, 5 min — dedups calls within one
content load or a burst of `/resolve`). `esbirkaVersionSubtreeBodies` (weight budget
`esbirka.subtree-cache-budget-mb`) backs the `/resolve` body of structural fragments.

**`/law/search/grouped` accepts every input shape; `/law/content` is strict — see §4.**

There is no flat `/law/search` and no bodiless `/law/fragments`; the navigation tree comes from
`/law/content`.

All are on the **public** security chain (`SecurityConfig.publicSecurityFilterChain`).
`SecurityConfig` uses an explicit allowlist with `anyRequest().denyAll()`, and the matchers are
**exact paths** — `/api/eli/law/content` does not cover a sibling under `/api/eli/law/`, so each
new endpoint must be listed individually or it 403s before `@PreAuthorize` runs.
---

## 4. Input Contracts — what each endpoint accepts (READ THIS FIRST, FE)

**`/law/search/grouped` answers every input shape** — it is the one endpoint a search box needs.
`/law/content` remains strict, because it renders a single act rather than searching. Behaviour
verified live 2026-08-27.

| Input the user typed | `/law/search/grouped` | `/law/content` |
|---|---|---|
| `49` (bare number) | ✅ groups, `ambiguous: true` | ❌ HTTP 400 |
| `49/` (mid-typing) | ✅ same as `49` | ❌ HTTP 400 |
| `49/19` (partial year) | ✅ narrowed to the 1900s | ❌ HTTP 400 |
| `49/1997` (číslo/rok) | ✅ 1 group, `ambiguous: false` | ✅ **the intended endpoint** |
| `49/1997 Sb.` | ✅ (suffix stripped) | ✅ (suffix stripped) |
| ELI IRI of the act, a znění or a fragment | — | ✅ (a version/fragment IRI also selects the znění) |
| `` (empty) | ✅ unfiltered groups | ❌ HTTP 400 |
| `civilním letectví` (starts with a letter) | ✅ **name mode**: one group per act, best first (REST only; SPARQL returns 0 groups) | ❌ HTTP 400 |
| `ab` (fewer than 3 letters) | ✅ 0 groups | ❌ HTTP 400 |

### FE routing: one box, one endpoint

Route **every keystroke** to `/law/search/grouped` (debounced — see §8), then call
`/law/content?law=<číslo/rok>` once the user commits to an act. No needle inspection, no
endpoint switching.

The needle is split on `/` into a **číslo prefix** and a **rok prefix**, and both halves are
prefix-matched, so results narrow monotonically as the user types and never blank mid-word:

```
(counts measured on the SPARQL provider)
q=49        → 11 groups, 323 acts, ambiguous
q=49/       → 11 groups, 323 acts   (a trailing slash carries no year)
q=49/19     → 11 groups, 163 acts
q=49/199    → 11 groups,  40 acts
q=49/1997   →  1 group,    1 act,  ambiguous: false, exactNumberMatch: true
```

`ambiguous: false` with one act is the FE's cue that the user has pinned an act and the year
prompt can be skipped.

### Notes on the split

- **The year is a prefix, not an equality.** `49/19` must return the 1900s rather than nothing —
  the FE searches per keystroke, and an equality filter would blank the list on every
  intermediate state.
- **Both query steps apply the year filter.** Step 1's `count` is year-scoped; if step 2 fetched
  every act of that číslo, a group would display 8 acts while claiming a count of 1.
- **`exactNumberMatch` compares the číslo half**, not the raw needle, so it is meaningful for
  qualified queries like `49/1997`.
- **A non-numeric year half is ignored rather than applied.** `49/abc` still returns the
  číslo-49 groups; filtering on an unmatchable year would blank results the user can still use.
- **A query starting with a letter is a name query** (`EsbirkaNameSearchResult`): it needs at
  least 3 letters (`MIN_LETTERS`), returns one group per act (`count: 1`) in rank order, and sets
  `truncated` when the result fills `limit`. A query starting with a digit stays in number mode,
  so `49/1997 Sb.` and `49 letectví` never reach name search.
- **`/law/content` requires a complete `číslo/rok` or an ELI IRI** — see below.

### Other input notes

- **`/law/content?law=` is strict.** It requires `číslo/rok` or an e-Sbírka ELI IRI at act,
  version or fragment level; a version/fragment IRI also selects the znění, and an explicit
  `versionIri` wins over it. A bare `49` is 400
  (`"Referenci zadejte ve tvaru číslo/rok…"`), by design — partial input is the FE's cue to use
  a search endpoint. A trailing `" Sb."` is stripped, and surrounding whitespace trimmed.
- **A missing act is also 400**, not 404 (`"Právní akt č. 999999/1997 nebyl nalezen."`).
- **`limit` is 1..50** (default 20); out of range is 400. It caps **groups**, not rows.
- **Search never 404s.** No match is HTTP 200 with an empty list/`groups`.
- **`/law/versions` takes full IRIs**, not `číslo/rok`, and 400s on anything
  failing `isEsbirkaEliIri` (host + `/eli/` prefix).
- **`/law/content?versionIri=` must belong to the law named by `law=`.** Passing a well-formed
  e-Sbírka version IRI from a *different* act is HTTP 400 (`"Znění … nepatří k právnímu aktu
  č. …"`), not a silent render of the wrong text. Pass a value straight from the same response's
  `versions[]` and this cannot happen. Omitting the parameter (or sending blank) means "latest".
  Note the same message is returned for a *non-existent* version of the right law (e.g.
  `…/1997/49/2020-01-01`, a date with no znění) — membership is the only check, so "wrong act"
  and "no such znění" are not distinguished.
- **Any host spelling is accepted everywhere.** `EsbirkaEliParser.canonicalizeHost` rewrites
  everything before `/eli/cz/` — any host, with or without `/esel-esb/` — and a relative
  `eli/cz/...` to `https://opendata.eselpoint.gov.cz/esel-esb`, on every e-Sbírka endpoint and the
  concept write paths. Responses always echo the **canonical** IRI, so a legacy value
  (`opendata.eselpoint.cz`, bare `eselpoint.cz/eli/cz/...`) replayed from storage renders normally
  instead of 400ing.

---

## 5. Flow A — Version Selection (znění)

### Contract

```
GET /api/eli/law/content?law=49/1997                 → latest znění
GET /api/eli/law/content?law=49/1997&versionIri=…    → that znění
GET /api/eli/law/content?law=<version or fragment IRI> → that znění
```

`versionIri` is optional: omitting it (or sending blank) renders the znění carried by a
version/fragment-level `law` IRI, else the latest.

### Resolution chain

```
law="49/1997"
   │
   ├─ parseNumberYear            → ("sb", "49", 1997)    [rejects partial input like "49";
   │                               an IRI supplies its own collection]
   ├─ resolveContentVersionIri   → explicit versionIri, else the IRI's version, else "" (latest)
   ├─ client.findLaw(sbirka, …)  → exact law lookup       [NOT a citation substring match]
   ├─ versionsReader.getVersions(lawIri) → all znění — a separate cached bean, so the
   │                               esbirkaLawVersions cache is shared with /law/versions
   ├─ selectVersion(versions, versionIri, ny)
   │     ├─ versionIri null/blank → pickLatest()  (the `latest` flag, falls back to newest)
   │     └─ versionIri supplied   → isEsbirkaEliIri() AND membership in `versions`
   ├─ client.fetchVersionContent → flat fragments + HTML bodies (SPARQL: one query;
   │                               REST: all /fragmenty pages, cached in esbirkaVersionContent)
   └─ assembleTree + renderBodyHtml
```

### Two guards that matter

**Membership check, not just IRI validity.** `SparqlIriValidator.isEsbirkaEliIri` only
validates host + `/eli/` prefix. A well-formed IRI belonging to a *different* act would pass
it and render that act's text under this law's header. `selectVersion` therefore requires the
IRI to appear in the resolved law's own version list — free, since the version list was already
fetched. It rejects *before* spending the ~2 MB content fetch.

**Canonicalise before the membership scan, not just before validation.** The scan compares
against `v.getIri()`, which comes from e-Sbírka and is therefore always canonical. A legacy-host
IRI that is only canonicalised for the *validity* check still fails membership — and reports
`"Znění … nepatří k právnímu aktu"`, a wrong-act error for a right-act request. Guarded by
`EsbirkaServiceImplTest` (`acceptsALegacyHostVersionIriAsAMember`).

The version list is fetched via `EsbirkaLawVersionsReader.getVersions(...)`, not `client.fetchVersions(...)`, so it
shares the `esbirkaLawVersions` cache. This matters for the switcher: because the content cache
key is version-aware, a user stepping through N znění of one law takes N content-cache misses,
and a direct client call would re-issue the identical version-list query on every one of them.

```java
key = "#root.target.normalizeLawRef(#lawRef) + '@' "
    + "+ #root.target.resolveContentVersionIri(#lawRef, #versionIri)"
```

`normalizeLawRef` collapses `"49/1997"`, `" 49/1997 "`, `"49/1997 Sb."` and the act's IRI to
one key; a collection other than `sb` prefixes the key (`sm:1/2020`), since a číslo/rok can exist
in several collections. `resolveContentVersionIri` keys a version IRI passed as `law` under its
own znění instead of colliding with the latest. Both cache keys run their input through a normaliser — `esbirkaLawVersions` is keyed on
`canonicalizeEsbirkaIri(#lawIri)` for the same reason: a legacy-host IRI is the same resource,
so keying on the raw string would issue the identical query twice and hold two copies of a
~2 MB result. The key helpers are `public` because SpEL calls them reflectively.

### Response header reflects what was rendered

`versionIri`, `versionEliPath`, `versionDate` and `versionLatest` always describe the znění
actually in `fragments` — never the latest, unless the latest is what was rendered.
`versionLatest` lets the FE mark a historical view without cross-referencing the list.
---

## 6. Flow B — Flat Search Ranking (removed)

There is no flat `/law/search`. Grouped search (§7) answers every input shape.

---

## 7. Flow C — Grouped Search (the ambiguity fix)

### Why a row cap cannot work

Grouping is only correct if it sees *every* act sharing a number. But the match sets are
unbounded for short needles (§2 scale table): `q=1` prefix-matches 12 037 acts. Any row limit
slices a group in half and recreates the original bug — a window full of one number's recent
years while the wanted law falls off the end.

So the cap applies to **groups**, not rows. `EsbirkaLawSearch.searchLawsGrouped` splits the
needle (`splitGroupedNeedle`), calls `EsbirkaClient.searchLawsByNumber(cislo, rok, limit)`, then
orders groups, caps them at `limit` and each group's list at `MAX_LAWS_PER_GROUP = 60`.

### REST provider: one call

`EsbirkaRestNumberSearch` issues one `POST /rozsirena-vyhledavani` for up to `ROW_LIMIT = 600`
rows:

- číslo: `CISLO_PRAVNIHO_AKTU ZACINA <prefix>` — `ROVNO` always returns nothing upstream.
- year: `ROK_VYHLASENI` rejects `ZACINA`, so a year prefix becomes a range
  (`19` → `VETSI_ROVNO_NEZ 1900` + `MENSI_ROVNO_NEZ 1999`).
- order `+kodDokumentuSbirky`: string order of the code puts every act numbered exactly `1` ahead
  of `10…`, so the exact-number group arrives complete. An empty needle orders `-datumVyhlaseni`.
- Rows are grouped by číslo client-side; when the match exceeds the fetched rows (`pocetCelkem`),
  the last fetched group may be partial and is dropped, and the result is `truncated`.
- A non-digit číslo or year prefix matches nothing and makes no upstream call.

On REST, a group's `count` is the number of acts fetched for that číslo (complete, since a
partial last group is dropped), not a separate aggregate.

### SPARQL provider: two-step query

```
Step 0  splitGroupedNeedle(q)                   → EsbirkaLawSearch
        "49/1997" → (číslo "49", rok "1997");  "49" → ("49", null)
              │
              ▼
Step 1  buildLawNumberGroupsQuery(cislo, rok, limit) → EsbirkaSparqlClient.searchLawNumberGroups
        SELECT ?cislo (COUNT(DISTINCT ?akt) AS ?pocet)
        FILTER(STRSTARTS(LCASE(STR(?cislo)), LCASE(?qNeedle)))
        FILTER(STRSTARTS(STR(?rok), ?rokNeedle))        ← only when a year was typed
        GROUP BY ?cislo  ORDER BY STRLEN(STR(?cislo)) ?cislo  LIMIT {limit}
              │
              │  distinct čísla + TRUE dataset-wide counts (year-scoped when a year was typed)
              ▼
Step 2  buildLawsByNumbersQuery(cisla, rok, 600) → EsbirkaSparqlClient.fetchLawsByNumbers
        FILTER(STR(?cislo) IN (?c0, ?c1, …))
        FILTER(STRSTARTS(STR(?rok), ?rokNeedle))        ← repeats step 1's year narrowing
        ORDER BY DESC(?rok) ?citace   LIMIT 600
              │
              ▼
Service groups rows by číslo, sorts each group newest-first, orders groups, builds the DTO.
```

**Both steps must apply the same year filter.** Step 1's `count` is year-scoped, so a step 2
that fetched every act of those čísla would display acts the count excludes — and bury the one
year the user asked for.

**The `rok-předpisu` join is added only when a year was typed.** A bare `49` must not pay for a
join it does not filter on; the aggregate is otherwise číslo-only by design.

**The year filter is `STRSTARTS(STR(?rok), …)`, not equality.** `rok-předpisu` is `xsd:gYear`,
and `STR()` reaches its lexical `"1997"` form. Prefix rather than equality because the FE
searches per keystroke — `49/19` must return the 1900s, not nothing.

Cost now tracks the size of the *answer*, not the *noise*: **~0.4 s even for `q=1`**. The added
`rok` join does not change that — `q=1/19`, the worst qualified shape, measured ~0.3 s.

**The group cap alone does not bound the response.** Group size is itself unbounded (~120 acts
per low číslo), so 50 groups would stream ~6 000 rows. Step 2 therefore carries a row cap
(`EsbirkaSparqlClient.GROUPED_ROW_LIMIT = 600`) and the service caps each group's displayed list
(`MAX_LAWS_PER_GROUP = 60`). Neither loses information: `count` is the dataset-wide total from
step 1's aggregate, independent of how many acts are fetched for display.

**Step 2 does not order by číslo.** The service re-buckets rows by číslo and sorts each bucket,
which would discard any server-side číslo ordering — sorting twice on the expensive side of the
wire is pure waste. `DESC(?rok)` is kept so the row cap keeps the *newest* acts.

**Step 1 uses `COUNT(DISTINCT ?akt)`, not `COUNT(*)`.** `COUNT(*)` counts solutions, so an act
carrying two `patří-do-sbírky` or `citace` values would inflate its group total.

**Prefix, not substring.** Nobody searching `49` means `1490`. `STRSTARTS` is both the correct
semantic and the cheaper one.

### Response shape

```json
{
  "query": "49",
  "ambiguous": true,
  "totalMatches": 204,
  "truncated": true,
  "groups": [
    { "cislo": "49",  "count": 120, "exactNumberMatch": true,  "laws": [ /* 120 acts, 2026→1945 */ ] },
    { "cislo": "490", "count": 21,  "exactNumberMatch": false, "laws": [ … ] }
  ]
}
```

| Field | Meaning |
|---|---|
| `ambiguous` | The user still has a choice: >1 group, or one group with >1 act. **False on zero matches** — that is "not found", not "pick a year". The FE's cue to prompt for a year instead of auto-selecting. |
| `totalMatches` | Acts across the returned groups, summed from the aggregate. |
| `truncated` | The group cap was filled, so more numbers match than were returned. FE should say "refine your search". |
| `count` | Total for that číslo — **not** the length of `laws`, which is capped for display. SPARQL: dataset-wide `COUNT(DISTINCT ?akt)`; REST: acts fetched in that group. Scoped to the year when the needle carried one. In name mode always 1. |
| `exactNumberMatch` | The group's číslo equals the needle's **číslo half** — true for `49` and for `49/1997` alike. |

### Group ordering

Exact-number match first, then **shortest číslo**, then číslo ascending — mirroring how people
type (`49` → `490` → `4900`).

Group size is deliberately **not** a criterion. Counts run 100+ for every low číslo, so
count-ordering would float whichever number happens to be most legislated rather than the one
the user typed.

---

## 8. Upstream Behaviour (hard-won)

### REST API

- **Not-found is HTTP 400**, not 404. `EsbirkaRestErrors` classifies by the `chyby[].kod` of the
  API's `Chyby` body, never by status: `DOKUMENT_NENALEZEN`, `FRAGMENT_NENALEZEN`,
  `NEPLATNE_STALE_URL`, `ZAZNAM_NENALEZEN` → `EsbirkaDocumentNotFoundException` → empty result.
  `NEPLATNY_API_KLIC` and our own request errors are 503 without counting toward the breaker.
- **The edge allows no burst.** Requests arriving less than ~20 ms apart are rejected.
  `EsbirkaRateGate` is a process-wide token bucket of capacity 1: departures at least
  `esbirka.rest.min-request-spacing-ms` (40) apart, at most `esbirka.rest.max-in-flight` (4)
  calls at once, a slot wait capped by `esbirka.rest.max-slot-wait-ms` (30 s). In-process state
  is valid because the backend runs as a single instance.
- **One deadline per `/api/eli` request.** `EsbirkaDeadlineFilter` gives each request
  `esbirka.rest.request-deadline-ms` (60 s), shared by rate-gate waits, calls and retries; each
  call's read timeout is cut to what remains (`esbirka.rest.timeout`, 20 s, per call).
- **Retries** (`esbirka.rest.retry.*`, 4 attempts) cover 429, non-JSON (edge HTML) responses and
  connection failures; each attempt passes the rate gate again.
- **Circuit breaker** (`esbirka.rest.circuit-breaker.*`) counts 5xx, call timeouts and connection
  failures — never not-found, 429, a bad API key or an exhausted deadline.
- The API key is sent only as a header and appears in no log line or exception message.

### SPARQL (Virtuoso)

#### `VALUES` on `číslo-předpisu` silently returns ZERO rows

e-Sbírka stores the number as an **explicitly typed** literal:

```json
{"type":"typed-literal","datatype":"http://www.w3.org/2001/XMLSchema#string","value":"49"}
```

This Virtuoso does not equate `"49"^^xsd:string` with the plain literal `"49"`, so
`VALUES ?cislo { "49" }` matches nothing — HTTP 200, no error, just an empty result.

**Binding the typed form does not help.** SPARQL 1.1 defines the two as the same term, so Jena
renders `"49"^^xsd:string` back down to `"49"` and the mismatch returns.

**Working shape: `FILTER(STR(?cislo) IN (…))`** — `STR()` sidesteps the datatype (~0.2 s).
`buildLawByNumberYearQuery` already used this (`STR(?cislo) = ?numNeedle`), which is why it
never hit the bug. Guarded by
`EsbirkaSPARQLQueryTest.lawsByNumbers_matchesOnStrNotValues_forVirtuosoDatatypeQuirk`.

Suspect this for **any** equality/`VALUES` against an e-Sbírka string predicate. The failure is
silent, so it reads as "no data" rather than a query bug. `STRSTARTS`/`CONTAINS` wrapped in
`STR()` are unaffected.

#### Boolean projections come back as `xsd:integer`

A projected comparison — `((?zneni = ?posledniZneni) AS ?isLatest)` — is returned as
`"1"^^xsd:integer`, **not** `"true"^^xsd:boolean`. `Literal.getBoolean()` throws on that; a
reader that maps the exception to `false` silently reports `latest: false` for every version.

`SparqlSolutions.literalBool` falls back to a numeric read (non-zero = true), then to the lexical form.
Guarded by `SparqlSolutionsBoolTest`. The helper is shared, so RPP/NKD/Fuseki mappers benefit too.

#### Never `COUNT(DISTINCT)` over version→fragment property paths

`FILTER NOT EXISTS { ?z má-fragment-znění/obsahuje-fragment/text-fragmentu ?t }` is fine, but
the `COUNT(DISTINCT)` form across versions **times out at 60 s** (join blow-up). Use `EXISTS`.

#### The endpoint rate-limits aggressively

Bursts — especially any dataset-wide scan — trigger an Azure Front Door WAF block:
`HTTP 403, "The request is blocked."` It persists for minutes and is *not* a query error.
Queries with an **unbound predicate** (`?s ?p ?o`) are also refused; enumerate predicates
explicitly. Never wire a per-keystroke search directly to this endpoint without debounce.

---

## 9. Fragment Tree Assembly

Both providers deliver a **flat** fragment list; `EsbirkaFragmentTree.assembleTree` rebuilds the
hierarchy.

- **REST:** `/fragmenty` pages are flat in document order. `EsbirkaRestMapper.toFragments`
  derives each parent from a depth stack over `hloubka` (carried across pages), uses the list
  index as the sort key, derives the citation from `zkracenaCitace` (`EsbirkaRestCitations`) and
  sanitises each `xhtml` body (`EsbirkaHtmlSanitizer`) before anything caches it.
- **SPARQL:** `má-fragment-znění` lists every fragment; the parent is `má-předka`, order is
  `pořadí-fragmentu-…`.

Two non-obvious behaviours of the tree assembly:

**Three structural roots, not one.** Direct children of any `<versionIri>/dokument/<container>`
are roots: `norma` (body), `poznamkypodcarou` (footnotes), `prilohy` (annexes). Detection is
structural via `DOKUMENT_INFIX`, so new containers work automatically.

**`frag_*` grouper nodes are never returned (SPARQL).** e-Sbírka nests text under intermediate
`…/par_N/frag_NNNN` nodes that `má-fragment-znění` omits. A naive "parent not in result set →
drop" rule lost 275/2499 rows (11 %, all text-bearing) on 262/2006. The fix is **path-walk
re-parenting**: walk the parent IRI up by path segments to the nearest existing node. Safe
because the IRI path provably mirrors `má-předka` (0/2210 mismatches). Unresolvable parents
surface as roots with a warn-log — never dropped.

Depth is capped at `MAX_FRAGMENT_DEPTH = 12` (deepest observed is 11, e.g. 89/2012); >5 000 rows logs a warning.

---

## 10. Known Traps

1. **SPARQL: `citace` and `má-předka` MUST be OPTIONAL on fragment queries.** Only `pořadí`
   may be required. This was not a 13 % loss but a total outage: version
   `…/1997/49/2025-11-01` has **2 508 fragments and zero `citace` values**, so the required
   join returned 0 rows and *the entire law rendered blank* (`fragments: []`, empty
   `bodyHtml`) at **HTTP 200** — it fails silently as "no data", never as an error.
   Verified live 2026-08-23; after the fix the same law returns 2 507 fragments
   / 2 497 text-bearing / 1.1 MB in ~1 s. A null `?parent` is safe — `assembleTree`'s
   path-walk re-parenting surfaces it as a root rather than dropping it.

   **Update 2026-08-24:** this is no longer version-specific — `citace-označení-fragmentu-…`
   now has **0 triples dataset-wide** (confirmed on 187/2006 too: 0 citace, 2 190/2 198
   bodies intact). The predicate is simply gone; the fragment citation is derived from IRI
   path segments instead. `buildResolveFragmentQuery` still required it and was silently
   returning nothing for *every* fragment-level `/resolve` — fixed on `dev` in #182.
   The general rule: **a required join to upstream data you don't control is a silent
   outage waiting to happen.** Assert optionality in tests, not just predicate presence.
2. **`0000-00-00` is not a "no content" marker.** All 117 601 versions carry text-bearing
   fragments, including all 45 958 `0000-00-00` placeholders. Hiding them is a UX choice, not
   a content filter.
3. **`latest: true` is not a has-fragments signal.** Multiple `latest=false` versions return
   full trees.
4. **Never hard-code version dates.** The dataset advances continuously.
5. **The SPARQL dataset has no law title as metadata.** The title
   (`ZÁKON / ze dne … / o civilním letectví`) lives as `dokument/prefix` *body fragments* on a
   znění. REST search rows carry `nazev`, which `EsbirkaLawTitle.displayName` turns into the
   display name; without it the display name falls back to `"Zákon č. " + citace`.
6. **The query-class comment listing dokument containers is incomplete** — it omits `prilohy`.

---

## 11. Component Map

```
EsbirkaController              /api/eli/**  — limit validation, Czech error messages,
                              fail-fast IRI shape check (legacy hosts allowed through)
        │
EsbirkaService (interface)
        │
EsbirkaServiceImpl            orchestrator: one call per operation, no cache of its own
        │
EsbirkaLawSearch              grouped (číslo) and name search, needle split (@Cacheable)
EsbirkaLawVersionsReader      versions of a law                            (@Cacheable)
EsbirkaLawContentReader       whole-version content, version selection    (@Cacheable)
EsbirkaLegalSourceResolver    /resolve: fragment citation and body
EsbirkaLawReference           číslo/rok and IRI parsing; canonicalises every IRI before use
EsbirkaFragmentTree           tree assembly, navigability, labels
        │
EsbirkaClient (interface)     esbirka.provider picks the implementation
        │
        ├─ sparql: EsbirkaSparqlClient   one method per query; maps ResultSet → models
        │       EsbirkaSPARQLQuery       query builders (ParameterizedSparqlString — never concatenation)
        │       HttpSparqlExecutor       shared pooled HttpClient, timeouts, exception mapping
        │
        └─ rest:   EsbirkaRestClient     e-Sbírka REST API (client/esbirka/*)
                EsbirkaRestNumberSearch  grouped number search request + client-side grouping
                EsbirkaRestNameSearch    suggester + title search; EsbirkaLawNameRanking merges
                EsbirkaRestReader        cached version list and whole-version pages (@Cacheable)
                EsbirkaRestMapper        REST payloads → the same models; StaleUrls ↔ IRIs
                EsbirkaRestTransport     API key header, EsbirkaRateGate, retries, breaker, deadline
                EsbirkaRestErrors        classifies `Chyby` bodies (not-found = HTTP 400)
                EsbirkaDeadlineFilter    one time budget per /api/eli request
```

Models: `LawModel`, `LawVersionModel`, `LawNumberGroupModel`, `FragmentModel`,
`FragmentResolutionModel`.
DTOs: `LawDto`, `LawVersionDto`, `LawSearchGroupDto`, `LawSearchResultDto`, `LawContentDto`,
`FragmentDto`, `ResolvedLegalSourceDto`.

Every user-supplied IRI is canonicalised (`EsbirkaEliParser.canonicalizeHost`) and then passes
`SparqlIriValidator.isEsbirkaEliIri` before interpolation — in that order, so a legacy host is
treated as a spelling rather than an invalid identifier. On SPARQL all needles are bound via
`ParameterizedSparqlString`, never concatenated; on REST a staleUrl is percent-encoded as one
path segment and query text is URL-encoded or sent in the JSON body.

---

## 12. Test Coverage

| Suite | Covers |
|---|---|
| `EsbirkaSPARQLQueryTest` | query text: `STR()` vs `VALUES`, `GROUP BY` cap, injection escaping |
| `EsbirkaGroupedSearchTest` | grouping, ambiguity flag, group ordering, dataset-wide counts, needle split (`49/1997`, partial years, `Sb.` suffix) |
| `EsbirkaLawContentCacheTest` | runs the **real cache manager** — key collisions, calls between the cached beans and legacy/canonical key sharing are only observable through the Spring proxy |
| `EsbirkaServiceImplTest` | version selection, membership guard, legacy-host acceptance, tree assembly edge cases |
| `EsbirkaControllerTest` | envelope shape, 400/503 mapping |
| `client/esbirka/*Test` | REST provider: `EsbirkaRestClientTest`, `EsbirkaRestTransportTest` (retries, breaker, key), `EsbirkaRestErrorsTest`, `EsbirkaRateGateTest`, `EsbirkaDeadlineFilterTest`, `EsbirkaRestCachingTest`, `EsbirkaRestMapperFragmentsTest`/`…VersionsTest`, `EsbirkaRestCitationsTest`, `EsbirkaRestIriContractTest`, `StaleUrlsTest`, `EsbirkaLawNameRankingTest`, `EsbirkaHtmlSanitizerTest` |

The cache-key, membership and cache-annotation guards were each **mutation-tested**:
reverting the fix makes the corresponding test fail with the original symptom.