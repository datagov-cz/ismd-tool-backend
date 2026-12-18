# The Diagram Layer: FE / REST Contract

The wire contract for the diagram feature: **thin on write, fat on read.** The backend joins layout rows to live concept content and applies each concept's overlay, so the FE receives a payload it can pass almost directly to ReactFlow. This document is the FE integration reference; see [`DIAGRAM_LAYER.md`](./DIAGRAM_LAYER.md) for why the model is shaped this way.

**What is a node, an edge, and a row.** The canvas draws each concept type in the shape that matches what it *is*:

| Concept type | Rendered as | Identity on the wire |
|---|---|---|
| `TRIDA` | a **node** (`classNode`) | `nodes[].id` = `iri:<full-iri>` |
| `VZTAH` | an **edge** between its two classes | `edges[].id` = the relationship's own **concept IRI** |
| `VLASTNOST` | a **row inside** its domain class's node | `nodes[].data.properties[].iri` |

A relationship is one edge, not a node with a link to each endpoint — it connects a `rdfs:domain` class to a `rdfs:range` class, which is exactly what the concept means. A property has only a domain (its range is a literal datatype), so there is no second concept to draw to; it is a row in the class that owns it.

**Incomplete concepts are not on the canvas.** A VZTAH missing its domain or range, and a domainless VLASTNOST, are simply not drawn — there is nothing to attach them to. They are placed by being dragged in from the ontology detail, which is the act that supplies the missing endpoint. This is why the read model never needs a "dangling edge" or "floating property" state.

## REST surface

Controller `DiagramController`, base `/api/diagram`. All responses wrap in `ApiResponseDto<T>`. All paths are authenticated (each must be in the SecurityConfig allowlist). This controller touches *layout + the pending-edit overlay*; **Převzít** fans out in-process to the existing concept services.

| Verb · Path | Purpose | Body → Response |
|---|---|---|
| `GET /all` | Lightweight, paginated list of every diagram across all ontologies, most recently updated first. Optional `userId` limits it to that user's ontologies; `limit` (1–100, default 20) and `offset` page it. Any authenticated user. | → `PageDto<DiagramSummaryDto>` (`items`, `totalCount`, `limit`, `offset`) |
| `GET /{ontologySlug}/list` | **The ontology's diagrams**, oldest first — identity and node count only. The navigation list: `diagramId` + `name` is the name-and-link pair. **Read-only; creates nothing.** | → `List<DiagramSummaryDto>` |
| `POST /{ontologySlug}/create` | **Create a new empty canvas.** A blank/absent `name` takes a numbered default, so a create with no name never fails. | `DiagramCreateDto` → `DiagramDto` |
| `PATCH /{ontologySlug}/{diagramId}/rename` | **Rename a canvas.** `name` is required and non-blank; renaming to the current name is a no-op. Touches neither layout nor staged edits. | `DiagramRenameDto` → `DiagramSummaryDto` |
| `GET /{ontologySlug}/{diagramId}/detail` | Load one diagram, layout joined to live concept content with overlays applied. An unknown id is a **404** — the read creates nothing. | → `DiagramDto` (fat, render-ready) |
| `GET /usage/concept/{conceptSlug}` | **Where is this concept drawn?** Every diagram whose canvas shows it, with a link and the structure that canvas displays. For the concept detail page. Any authenticated user. | → `DiagramConceptUsageDto` |
| `PUT /{ontologySlug}/{diagramId}/layout` | **Save the diagram — the only layout write.** Persists layout (positions, viewport, edge waypoints) *and* the staged structural overlays. **No RDF.** | `DiagramLayoutDto` → `DiagramDto` (fat, hydrated) |
| `POST /{ontologySlug}/{diagramId}/materialize` | **Materialize.** Apply each staged change via the existing concept CRUD → outbox → RDF. Refuses with a conflict report when a sibling diagram stages the same concept — see below. | → `MaterializeResultDto` |
| `DELETE /{ontologySlug}/{diagramId}` | Delete one diagram, its layout and its staged edits. **The ontology's concepts are untouched.** | → `null` |

### Paths nest the diagram under its ontology

`/{ontologySlug}/{diagramId}/…` rather than `/{diagramId}/…`, so every write keeps authorizing the slug through the existing `belongsToUserBySlug` — no new security expression, and no new path that could fall through the SecurityConfig allowlist to `denyAll`.

The slug does **not** constrain the id travelling beside it, so the service additionally asserts that the diagram belongs to the named ontology. Addressing another ontology's diagram through your own slug is a **404** (not 403 — the response must not confirm that the id exists elsewhere).

### ⚠ Breaking change: a diagram is created explicitly

Previously `GET …/detail` returned an empty stand-in canvas for an ontology with no diagram, and the first `PUT …/layout` with `version: 0` brought the row into existence. Neither works now — there is no id to address.

**The first-open flow is:** `GET /{slug}/list` → if empty, `POST /{slug}/create` → `GET /{slug}/{diagramId}/detail`.

Reads stay strictly read-only, which is deliberate: a non-owner opening someone else's ontology must not be able to bring a `diagrams` row into existence.

**Diagram names are unique within their ontology** (they are how a user tells two canvases apart, in the picker and in search). A clash on create or rename returns **409** with `errorCode: "DIAGRAM_NAME_CONFLICT"` rather than a generic constraint error.

**One write endpoint.** Layout and structural staging travel in the same call. There is no `PATCH …/nodes/overlay` — it was removed. The canvas holds its whole state client-side and already sends the full layout on every Save, so a separate per-edit round-trip bought nothing and created a second source of the version counter.

**Canvas membership rides the layout save.** There is no dedicated add/remove-node endpoint. Because `nodes[]` is an idempotent full-replace, **add** = include the node (a bare `{id, position}` for a concept not yet on the canvas; the `DiagramDto` response hydrates its label/type/slug from live RDF) and **remove-from-canvas** = omit it. The concept is never touched by either — the single RDF delete the diagram causes is implicit, inside op 6, handled by `/materialize`.

**No concept-delete endpoint, no coverage endpoint.** Creating a concept from the canvas calls the existing `POST /api/concept/{slug}/create` (a property/relationship may be created without a domain), then the FE places it by including it in the next `PUT …/layout`. Coverage ("which concepts are not on the canvas") is a **client-side set-diff** — the FE already holds the full ontology concept list and the on-canvas node IRIs; no server round-trip.

**Node id convention.** `iri:<full-iri>` for every node (all nodes reference a concept). ReactFlow only requires `node.id` be a unique string; this scheme is stable across reloads and lets `PUT …/layout` add a node by IRI without a prior server round-trip.

## Finding diagrams — `GET /api/diagram/all` and `type=DIAGRAM` search

Two ways to surface diagrams to the user:

- **List:** `GET /api/diagram/{ontologySlug}/list` → `List<DiagramSummaryDto>` (`diagramId`, `name`, `ontologySlug`, `graphName`, `ontologyLabel`, `nodeCount`, `updatedAt`) for one ontology; `GET /api/diagram/all` for every ontology, as a page (`PageDto`). `ontologyLabel` is the ontology's `skos:prefLabel` (language → value), absent when it has none or Fuseki is unreachable. Any authenticated user; lightweight (no live-content join).
- **Search:** `GET /api/search?type=DIAGRAM` returns **one `SearchResultDto` per diagram** — an ontology with three canvases contributes three rows, matched on the ontology slug **or the diagram's own name**. On a default search (`type` omitted) diagram rows appear alongside `ONTOLOGY`/`CONCEPT` rows; NKD is skipped for `type=DIAGRAM`. `SearchResponseDto.totalDiagrams` carries the total.

**Routing a DIAGRAM search result → diagram detail (bypassing ontology detail).** A DIAGRAM `SearchResultDto` is:

| Field | Value | FE use |
|---|---|---|
| `type` | `DIAGRAM` | branch on this |
| `slug` | the **ontology slug** | half the routing key → `GET /api/diagram/{slug}/{diagramId}/detail` |
| `diagramId` | the diagram's id | **the other half of the routing key** |
| `label` | the **diagram's own name** | what distinguishes two canvases of one ontology in a result list |
| `iri` | synthetic `{graphName}#diagram-{id}` | **dedup-only — do not link on it**; it keeps a DIAGRAM row from collapsing into the ontology's `ONTOLOGY` row on a `type=null` pass, and keeps an ontology's diagrams from collapsing into each other |
| `id` | the diagram row id | same value as `diagramId`; not a concept id |
| `ontologyIri` | the ontology graph IRI | if you need the ontology identity |
| `isPublished` | the **ontology's** publish state | a diagram has none of its own — it is exactly as visible as its slovník |
| `lastModified` | diagram `updatedAt` | |

**Publish scoping.** A diagram mirrors its ontology's visibility. `?source=UNPUBLISHED` returns only
diagrams of unpublished ontologies (and `totalDiagrams` counts only those); with no publish filter
(`source=ISMD`/`ALL`) diagrams come back regardless of publish state. There is no published-only
source, and no way to publish a diagram independently of its ontology.

So: on `result.type === 'DIAGRAM'`, navigate straight to the diagram using `result.slug` **and `result.diagramId`**. Never derive a link from `result.iri` for DIAGRAM rows.

## Authorization

| Call | Owner | Other authenticated user | Anonymous |
|---|---|---|---|
| `GET …/all`, `GET …/list`, `GET …/detail`, `GET /usage/concept/…` | 200 | **200** | 401 |
| `PUT …/layout` | 200 | **403** | 401 |
| `POST …/materialize` | 200 | **403** | 401 |
| `POST …/create`, `PATCH …/rename`, `DELETE …/{id}` | 200 | **403** | 401 |

**Reads are open; staged edits are not.** **Any authenticated user** may read any ontology's diagram (`isAuthenticated()`), matching the codebase-wide read posture where every authenticated caller sees all graphs. Staged edits are the owner's draft: only the ontology's owner or an admin (`canSeePendingEdits`) gets them. Everyone else gets the live diagram: `pendingEdits` is empty, no node, row or edge carries a `pendingEdit`, and on `/usage/concept/{slug}` a placement on such a diagram shows live structure with `pending: false`. The write paths are ownership-scoped via `belongsToUserBySlug`.

**Write authorization scopes the slug *and* the IRIs.** `belongsToUserBySlug` authorizes the ontology in the path, but every concept IRI travels inside the request body, so the write path additionally requires each concept the edit **writes** to belong to the diagram's own ontology graph — the overlay's `conceptIri`, its `domain`, and op 6's `addBroaderOn`. A foreign IRI there fails with **400** and persists nothing; the same check re-runs at materialize (`FOREIGN_CONCEPT`). Endpoints that are only **referenced** (`range`, `broaderConcept`, `exactMatch`, op 6's `broader`) and node placement itself may be foreign — see *Nodes — membership*. A concept row that is simply *missing* is not rejected — that is a deleted concept, reported as `skippedStale`.

**Reads never write.** `GET …/detail` is read-only: an unknown diagram id is a 404, so a non-owner opening someone else's canvas cannot bring a `diagrams` row into existence. A row appears only through `POST …/create`. A diagram belongs to whoever owns its ontology; there is no separate diagram-owner field.

## Read — `GET /api/diagram/{ontologySlug}/{diagramId}/detail` → 200 · `DiagramDto`

The backend has already joined layout rows to live concept content and applied each node's overlay.

```jsonc
{
  "diagramId": 4,
  "name": "Pohled HR",            // unique within the ontology
  "ontologySlug": "pracovni-pomer",
  "version": 7,                   // echo this in the next PUT …/layout (optimistic lock)
  "viewport": { "x": -120, "y": 40, "zoom": 0.85 },

  // nodes are CLASSES only — a relationship is an edge, a property is a row below
  "nodes": [
    {
      "id": "iri:https://…/pojem/zamestnanec",
      "type": "classNode",
      "position": { "x": 240, "y": 80 },
      "parentId": null,
      "collapsed": false,           // round-trips: what you sent on PUT …/layout comes back here
      "hiddenProperties": [],       // round-trips too: the VLASTNOST IRIs removed from this class
      "data": {
        "conceptType": "TRIDA",
        "iri": "https://…/pojem/zamestnanec",
        "slug": "pracovni-pomer-zamestnanec",       // FE deep-links to /detail
        "label": { "cs": "Zaměstnanec", "en": "Employee" },
        "stale": false,                              // true ⇒ referenced concept was deleted
        "unavailable": false,                        // true ⇒ its graph could not be read; NOT deleted
        "hasPendingEdits": false,
        "readOnly": false,                           // true ⇒ a FOREIGN concept: render non-editable
        // the class's VLASTNOSTi, rendered as rows inside the node. Always present (empty, never null)
        // and ordered by label, so rows do not reshuffle between reads.
        "properties": [
          {
            "iri": "https://…/pojem/datum-narozeni",
            "slug": "pracovni-pomer-datum-narozeni",
            "label": { "cs": "datum narození" },
            "rangeResolved": { /* the datatype — the row's right-hand column */ },
            "stale": false,
            "hasPendingEdits": true,
            "pendingEdit": { "domain": "https://…/pojem/osoba" }   // staged move to another class
          }
        ]
      }
    },
    {
      "id": "iri:https://…/pojem/organizace",
      "type": "classNode",
      "position": { "x": 720, "y": 80 },
      "data": {
        "conceptType": "TRIDA", "iri": "https://…/pojem/organizace",
        "label": { "cs": "Organizace" }, "stale": false, "unavailable": false, "hasPendingEdits": false,
        "properties": []
      }
    }
  ],

  "edges": [
    {
      // A VZTAH: ONE edge between its two classes, carrying its own concept identity.
      // id IS the relationship's concept IRI — it is unique per edge and stable across reloads.
      "id": "https://…/pojem/je-zamestnan-u",
      "source": "iri:https://…/pojem/zamestnanec",   // its rdfs:domain  (live ⊕ overlay)
      "target": "iri:https://…/pojem/organizace",    // its rdfs:range   (live ⊕ overlay)
      "type": "relationEdge",
      "segments": [{ "x": 120, "y": 40 }],   // FE-only routing waypoints; omitted when default-routed
      "data": {
        "edgeKind": "VZTAH",
        "pending": true,                     // an endpoint comes from an unmaterialized overlay
        "asserted": true,                    // always true for a VZTAH; see the table below
        "conceptType": "VZTAH",
        "iri": "https://…/pojem/je-zamestnan-u",
        "slug": "pracovni-pomer-je-zamestnan-u",
        "label": { "cs": "je zaměstnán u" }, // label is live-only; NOT editable via the overlay
        "stale": false,
        "hasPendingEdits": true,
        "pendingEdit": { "range": "https://…/pojem/organizace" }   // repointed, not yet in RDF
      }
    },
    {
      // A bare RDF triple — no concept behind it, so `data` carries no iri/label.
      // An edge with a non-null data.iri is concept-backed (selectable, stageable, deep-linkable);
      // one without is a plain hierarchy/equivalence link. That is the FE's discriminator.
      "id": "edge|SUBCLASS_OF|https://…/pojem/zamestnanec|https://…/pojem/osoba",
      "source": "iri:https://…/pojem/zamestnanec",
      "target": "iri:https://…/pojem/osoba",
      "type": "hierarchyEdge",
      // stale/unavailable/hasPendingEdits are ALWAYS present here, as on every other placed element.
      // stale: true ⇒ the target concept was deleted underneath the canvas; the edge keeps its place.
      // asserted: is the TRIPLE in RDF right now? Distinct from stale, which is about the CONCEPT.
      "data": { "edgeKind": "SUBCLASS_OF", "pending": false, "asserted": true,
                "stale": false, "unavailable": false, "hasPendingEdits": false }
    }
  ],

  // EVERY staged edit, whether or not the canvas renders its concept. Always present (empty, never null).
  // `pendingEdits.length` drives the "Převzít N changes" affordance.
  "pendingEdits": [
    { "iri": "https://…/pojem/je-zamestnan-u",
      "conceptType": "VZTAH",
      "slug": "pracovni-pomer-je-zamestnan-u",
      "label": { "cs": "je zaměstnán u" },
      "stale": false,                          // true ⇒ the concept was deleted underneath the diagram
      "unavailable": false,                    // true ⇒ its graph could not be read right now
      "pendingEdit": { "range": "https://…/pojem/organizace" } }
  ]
}
```

**`nodes[]` is the canvas: classes only.** A relationship is in `edges[]`, a property in its class's `data.properties[]`. Neither is ever a node — no filtering by `conceptType` is required on the client.

**`pendingEdits[]` is the one stable home for staged work.** It is *complete*, not a leftover: a concept the canvas draws carries its overlay on that element **and** appears here. That redundancy is deliberate — canvas membership changes constantly within a session (drag a class off, drag it back), and a list holding only the invisible edits would move an entry in and out on every such change, forcing the client to re-derive which of four places owns each edit after every save. Identity is the concept IRI; read the edit from here and treat the copy on a node/edge/row as a rendering convenience.

**A node carries no `version`.** The version belongs to the diagram; the key is absent from every node, not present-and-null.

### `stale` vs `unavailable` — two different absences

Both mean "no live content for this IRI", and they are **never both true**. They call for opposite reactions, which is why they are two flags:

| flag | what happened | what the user should be told |
|---|---|---|
| `stale: true` | the concept's graph **was read** and the concept is not in it | it was **deleted** underneath the canvas — offer remove-from-canvas or recreate |
| `unavailable: true` | the concept's graph **could not be read at all** | a temporary upstream problem; the concept is presumed intact — render it unresolved (greyed, spinner, "cannot load right now") and let a reload settle it |

`unavailable` can only ever be true for a **foreign** concept — one from another ontology or NKD. The diagram's own graph fails closed: if it cannot be read, the whole request is a **502** and there is no body to carry a flag. A foreign graph fails open instead, because one unreachable external ontology must not take a whole canvas down.

**Never present `unavailable` as a deletion.** Offering remove-or-recreate over a Fuseki blip invites the user to destroy content that is perfectly intact.

**The pair is on every placed element, not just nodes** — `nodes[].data`, `edges[].data`, `nodes[].data.properties[]` and `pendingEdits[]`, all derived the same way. Both keys are always present on each of them.

#### A placed element whose RDF is gone stays on the canvas

**The layout may diverge from RDF, and the divergence is shown rather than silently resolved.** If someone deletes a concept or a triple your canvas draws, the element **keeps its place** and comes back flagged `stale: true` — it does not disappear. The user did not ask for that deletion and must not lose work without being told; only **materialize** treats the divergence as a conflict.

This is a behaviour change. Previously a deleted concept took its edge or property row off the canvas with no signal at all, while a deleted *class* was correctly flagged — the same event was reported for one element type and hidden for three.

**Changes the user makes on this canvas are the opposite case and apply immediately.** Dragging a class off the canvas, or omitting an edge from `edges[]`, takes it off at once, because that is exactly what they asked for. The direction of the change decides: **from outside → flag it; from this canvas → apply it.** Note that for a hierarchy edge the canvas-side instruction is the row's **omission**, not an overlay — staging `broaderConcept` without also dropping the row leaves the edge drawn and merely `pending`.

#### `asserted` vs `pending` — is the triple there, and is one on its way?

A `SUBCLASS_OF`/`EXACT_MATCH` edge is drawn because a row places it, so these two flags describe what *backs* it, not whether it renders. They are independent, and three of the four combinations occur:

| `asserted` | `pending` | Meaning | Render as |
|---|---|---|---|
| `true` | `false` | settled — in RDF, nothing staged | a normal edge |
| `false` | `true` | staged — Převzít will write the triple | provisional (dashed, badged) |
| `false` | `false` | **drawn, backed by nothing** | see below |
| `true` | `true` | cannot occur — `pending` is defined as staged ∧ ¬asserted | — |

**The third row is the one that needs its own treatment.** It means the user placed the edge and no triple asserts it: either it was drawn without staging the RDF, or the triple was **deleted underneath the canvas** by an edit elsewhere. `stale` does not cover that second case — that flag answers whether the *concept* is gone, and a triple can vanish while both endpoints live on perfectly well.

Without `asserted` these edges were indistinguishable from settled ones, which is how a hierarchy destroyed by a bad overlay could render exactly like an intact one. Give the user *some* signal here — at minimum a tooltip — so an unbacked edge cannot pass for a real one.

`asserted` is always `true` for a `VZTAH`: a relationship edge exists because its concept does, and a deleted one is reported through `stale` instead.

A stale element carries no live content — no `label`, no `rangeResolved` — since there is nothing left to read. Its identity (`iri`) and its place on the canvas are intact, which is enough to render it and offer remove-or-recreate.

`edgeKind` (read-side only) ∈ `VZTAH` · `SUBCLASS_OF` · `EXACT_MATCH`.

`DOMAIN` and `RANGE` do not exist — a relationship is one edge between its two classes, not a node with a link to each. `SUB_PROPERTY` and `SUB_RELATION` (`rdfs:subPropertyOf` between two properties or two relationships) are **not rendered on the canvas**: neither endpoint is a node, so the link has nothing to attach to, and the business semantics are undefined pending a requirement. The relation itself is unaffected — it stays fully supported in the normal concept editor.

## Concept → diagrams — `GET /api/diagram/usage/concept/{conceptSlug}` → 200 · `DiagramConceptUsageDto`

The inverse of the read above, for the **concept detail page**: given a concept, which canvases draw it? Returns one `placements[]` entry per diagram, each carrying the name-and-link pair (`ontologySlug` + `diagramId`) plus the structure that canvas shows.

```jsonc
{
  "conceptIri": "https://…/pojem/je-zamestnan-u",
  "conceptName": { "cs": "je zaměstnán u" },
  "conceptSlug": "je-zamestnan-u",
  "placements": [
    { "diagramId": 5, "diagramName": "Hlavní diagram", "ontologySlug": "pracovni-pomer",
      "kind": "EDGE",
      "domain": { "iri": "https://…/pojem/zamestnanec", "conceptSlug": "zamestnanec",
                  "conceptName": { "cs": "Zaměstnanec" } },
      "range":  { "iri": "https://…/pojem/organizace",  "conceptSlug": "organizace",
                  "conceptName": { "cs": "Organizace" } },
      "broader": [], "exactMatch": [], "pending": false }
  ]
}
```

**An empty `placements[]` is a normal answer**, not a 404 — the concept exists but no canvas draws it. A 404 means the *slug* is unknown.

### `kind` — three ways to be "on the canvas"

The question sounds like one lookup but is three, because membership is recorded in three different places. `kind` tells the FE what it is looking for, and is **not** a synonym for the concept's type:

| `kind` | Drawn as | Membership lives in |
|---|---|---|
| `NODE` | a class cell | a `diagram_nodes` row |
| `EDGE` | a relationship line | a `diagram_edges` row keyed by the VZTAH's own IRI |
| `PROPERTY_ROW` | a row **inside** its class's cell | a node of its domain class (staged ⊕ RDF), minus that node's `hidden_properties_json` |

For `PROPERTY_ROW`, `hostClass` names the class whose cell renders the row — without it the user is told "it is on this diagram" with no way to find it. It is absent for the other kinds.

A property is reported where the canvas draws it: in a placed node of its domain class — the domain staged on that diagram when the caller may see it, else `rdfs:domain` — that has not hidden it. A node that merely lists it is not enough.

### Structure is per diagram, `pending` says why

`domain` / `range` / `broader` / `exactMatch` are resolved (`{iri, conceptName, conceptSlug, …}`), not bare IRIs, and they are reported **as that diagram currently shows them**: live RDF with that diagram's own staged overlay layered on top, field by field. So two placements of the same concept can legitimately disagree — that disagreement is the point, and `pending: true` marks the canvas whose staged edit causes it.

`domain`/`range` are null for a class, which has neither. `broader`/`exactMatch` are `[]` rather than null when there are none.

### Performance

One PG query for all three membership shapes, one for the overlays, one hierarchy `SELECT`, and one batched (per-IRI cached) resolve for every IRI any placement mentions — **regardless of how many diagrams come back**. It deliberately does *not* reuse `GET …/detail`, which fetches an entire ontology graph per diagram; answering this that way would cost a whole-graph fetch per listed diagram. A concept on no canvas short-circuits in Postgres and never touches Fuseki at all.

## Write — Save: `PUT /api/diagram/{ontologySlug}/{diagramId}/layout` · `DiagramLayoutDto`

One call carries everything: layout **and** the structural overlays. Strip ReactFlow's transient fields (`selected`, `dragging`, `measured`) and send only what persists. The backend ignores node `data` content — structural intent travels in `overlays`, never in a node's `data`.

### The one rule to internalise

**`nodes` and `edges` are a full replace. `overlays` is additive across concepts — but each entry is a full replace of that one concept's overlay.**

| Field | Omitted / `null` | `[]` |
|---|---|---|
| `version` | **400** — always required | — |
| `nodes` | **400** — always required | canvas emptied (staged edits are untouched — a separate table) |
| `nodes[].visibleProperties` | that class's stored list **kept** | that class's stored list cleared (live rows still render) |
| `nodes[].hiddenProperties` | that class's hidden rows **kept** | every row hidden on that class shows again |
| `edges` | **edge membership untouched** | every edge removed from the canvas |
| `edges[].segments` | that edge's stored routing **kept** | routing cleared to default |
| **`overlays`** | **staged edits untouched** | **staged edits untouched** |

A concept absent from `overlays` keeps whatever is staged on it. The **only** way to discard an overlay is an entry carrying `conceptIri` and nothing else.

**Additive across concepts, replace within one.** An entry is that concept's *whole* overlay, not a per-field patch: it replaces the staged edit outright, so any overlay field the entry omits is dropped. To change one predicate and keep the rest, send the concept's full staged intent — the read hands it back to you in `pendingEdits[]`, so re-send that object with your change applied.

```jsonc
// staged: { "broaderConcept": ["…/trida-b"] }
{ "conceptIri": "…/trida-a", "exactMatch": ["…/trida-c"] }
// result: { "exactMatch": ["…/trida-c"] }   ← broaderConcept is GONE, not merged
{ "conceptIri": "…/trida-a", "broaderConcept": ["…/trida-b"], "exactMatch": ["…/trida-c"] }
// result: both kept                          ← send the whole overlay
```

**Layout and staged edits are independent.** They live in separate tables, so removing a node from the canvas never discards its staged edit, and staging an edit never puts a concept on the canvas. Removal is pure presentation and carries no RDF intent; discarding is its own explicit instruction.

> **Why `overlays` differs from `edges`.** A staged overlay need not appear in a read at all — its endpoint class may be off-canvas, or the concept may have been deleted underneath the diagram — so the client cannot be asked to echo back what it was never shown. Treating omission as discard would destroy staged work on every save built from canvas state, which is exactly how a ReactFlow-driven autosave is built. The asymmetry is deliberate; do not "fix" it by sending `overlays: []` defensively.

```jsonc
{
  "version": 7,
  "viewport": { "x": -120, "y": 40, "zoom": 0.85 },
  // classes only; a relationship or property is never a node
  "nodes": [
    { "id": "iri:https://…/pojem/zamestnanec",
      "position": { "x": 240, "y": 80 }, "parentId": null, "collapsed": false,
      // the VLASTNOST rows this class renders — a flat IRI array; omit the key to leave them untouched
      "visibleProperties": ["https://…/pojem/datum-narozeni"] },
    // parentId/collapsed are optional — omitted or null means no parent / not collapsed
    { "id": "iri:https://…/pojem/organizace",
      "position": { "x": 720, "y": 80 }, "visibleProperties": [] },
    // a concept from ANOTHER ontology — placed like any other node; the server marks it read-only
    { "id": "iri:https://…/jiny-slovnik/pojem/osoba",
      "position": { "x": 1100, "y": 80 }, "visibleProperties": [] }
  ],
  // membership + waypoints. Echo the id you were given on read; for an edge the user has JUST drawn,
  // build the id with diagramEdgeId() and send edgeKind/source/target as a cross-check.
  "edges": [
    { "id": "https://…/pojem/je-zamestnan-u",              // a VZTAH: its concept IRI
      "segments": [{ "x": 120, "y": 40 }] },
    { "id": "edge|SUBCLASS_OF|https://…/pojem/zamestnanec|https://…/pojem/osoba",
      "segments": [] },                                    // [] or omitted = default routing
    { "id": "edge|SUBCLASS_OF|https://…/pojem/brigadnik|https://…/pojem/zamestnanec",
      "edgeKind": "SUBCLASS_OF",                           // newly drawn: id cross-checked
      "source": "iri:https://…/pojem/brigadnik",
      "target": "iri:https://…/pojem/zamestnanec" }
  ],
  // staged structural edits — ADDITIVE; omit the whole key to leave staged work alone
  "overlays": [
    { "conceptIri": "iri:https://…/pojem/je-zamestnan-u",
      "range": "https://…/pojem/organizace" }
  ]
}
```

### Nodes — membership

**`nodes[]` is authoritative for canvas membership.** A node present is kept (or **added** if its IRI is new to the canvas; the response hydrates its live content), a node omitted is **removed from the canvas** (the concept is untouched, and so is any edit staged on it). Adding a node needs only `{id, position}`; the backend joins the rest from live RDF.

**Classes only.** A VZTAH travels in `edges[]` and a VLASTNOST inside its class's `visibleProperties[]` — never as a node, in either direction.

**Placing a concept from another ontology needs nothing special.** Send the node like any other; a concept belonging to a *different* ontology (or to NKD) is accepted and stored read-only, so the user can draw a relationship from a concept they own to one they do not. It renders with `data.readOnly: true` and its label fetched from the graph that owns it.

**Foreignness is derived, never declared.** The server resolves it from the concept's own graph on every save — there is no request field for it, so a node can be neither falsely locked nor falsely made editable, and a client that simply echoes back what it read always saves correctly. (`data.readOnly` is response-only; do not send it back.)

⚠️ **Read-only means never the SUBJECT of an edit.** An `overlays[]` entry whose `conceptIri` is a foreign concept is a 400 at save and `FOREIGN_CONCEPT` at materialize — materializing it would write another ontology's RDF.

**What a foreign concept may be is the OBJECT of a triple in your own graph**, which is the whole point of placing one. The rule follows that distinction, endpoint by endpoint:

| Overlay field | Foreign allowed? | Why |
|---|---|---|
| `conceptIri` (the subject) | ❌ | The concept being edited |
| `domain` | ❌ | The class the VZTAH/VLASTNOST hangs off — the *origin* of the link, and it must be yours |
| `range` | ✅ | Becomes the object of a triple in your graph |
| `broaderConcept`, `exactMatch` | ✅ | Same — your concept points at theirs |
| `convertToHierarchy.addBroaderOn` | ❌ | The class that gets edited |
| `convertToHierarchy.broader` | ✅ | Only referenced |

So a VZTAH your ontology owns may point **at** a foreign class (`range`), but a VZTAH may never hang **off** one (`domain`). Both are checked at save and re-checked at materialize.

### `nodes[].visibleProperties` — the rows a class last rendered

> ⚠️ **Renamed.** This key was `properties` on the write side. It is now **`visibleProperties`**, matching the column it writes and no longer colliding with the read side's `data.properties`, which is a different shape (whole `PropertyRow` objects, not IRIs). Its semantics changed in the same release — see the table below.

**A flat array of VLASTNOST IRIs.** Property rows are **derived, not curated**: on read, every VLASTNOST of this ontology whose domain (staged overlay, else `rdfs:domain`) is a class on the canvas renders as a row inside that class — including one created in the concept form after the diagram was saved. The list does not decide which rows render. Its one job is to keep a **deleted** property visible: an IRI on the list whose concept is gone renders as a `stale` row in that class, so the loss is shown rather than silent.

**The key is three-way, like `overlays` and edge `segments` — it is NOT a plain full replace:**

| you send | result |
|---|---|
| key omitted, or `null` | **no-op** — the stored rows are kept |
| `[]` | the class renders **no** rows |
| `["iri-a", "iri-b"]` | exactly those rows, replacing whatever was stored |

Omitting the key and sending `[]` are **different**. A client that does not manage the list can leave the key out of every node and never disturb what is stored; only an explicit `[]` clears it. (This changed — omitting the key previously cleared the rows, so a Save built from a partial node shape silently blanked them.)

Note the read and write shapes differ, which is why they no longer share a name: the read returns rich `PropertyRow` objects under `data.properties`, the write takes bare IRIs under `visibleProperties`, so a Save maps `node.data.properties.map(p => p.iri)`.

Omitting a live property from this list changes nothing on the canvas — hiding is `hiddenProperties`, below. **Moving a property to another class** is staging `{"domain": "<new class>"}` on its overlay; the row follows the staged domain on the next read. Send the rows you render, so a property deleted later still leaves its stale row behind.

### `nodes[].hiddenProperties` — rows removed from a class

**A flat array of VLASTNOST IRIs the user removed from this class's cell.** A property listed here renders no row in this class, stale or live. It is layout only: nothing is staged and RDF is untouched. Hiding is **per class** — once the property's domain is staged onto another class, the row renders there. Properties created later are not affected; they appear as usual.

Three-way like `visibleProperties`: omitted or `null` keeps what is stored, `[]` shows every hidden row again, a list replaces it. A client that does not manage hiding leaves the key out.

### Edges — explicit canvas membership

**An edge persists `id` and `segments`.** `edgeKind` is never stored, and `source`/`target` are never read from a column while the edge's concept exists: a stored endpoint could silently contradict the edge it duplicates, which is precisely the drift the diagram layer is built to prevent. The only stored endpoints are the last-known ones (`last_known_source`/`last_known_target`), read solely when the backing concept was deleted.

Where they *are* read from differs by kind, and it follows from the id:

- `SUBCLASS_OF` / `EXACT_MATCH` — the id **is** `edge|KIND|source|target`, so kind and both endpoints are recovered from it. They cannot drift from the row because they are the row. Live RDF ⊕ overlay is consulted only to annotate the edge (`pending`, `stale`), never to decide it exists.
- `VZTAH` — the id is just the relationship's IRI and encodes nothing about endpoints, so they are re-derived from `live ⊕ overlay` on every read. To change where a relationship points, stage `{domain, range}` on its overlay; the edge follows. (A deleted VZTAH falls back to the row's last-known endpoints so it can still be drawn, flagged `stale`, rather than vanishing.)

#### Drawing a *new* hierarchy or equivalence edge — build the id with `diagramEdgeId()`

A class node's id is its own IRI, but a `SUBCLASS_OF`/`EXACT_MATCH` edge is a **bare triple with no concept behind it**, so it has no identity of its own — its id is built from its endpoints. An edge the user has just drawn therefore has no id from a previous read, and a ReactFlow uuid is **rejected with 400**: the id is the only place a triple edge's kind and endpoints are recorded, so a uuid would store a row nothing can resolve.

Assemble the same id the server projects, and use it from the very first save. It then matches on write and on every read after, so there is nothing to re-map when the response comes back:

```ts
import type { DiagramEdgeKind } from './generated'  // 'VZTAH' | 'SUBCLASS_OF' | 'EXACT_MATCH'

/** Strips the `iri:` prefix a node id carries; a bare IRI passes through. */
const conceptIri = (nodeId: string): string =>
  nodeId.startsWith('iri:') ? nodeId.slice('iri:'.length) : nodeId

/**
 * The canvas-membership id for an edge, identical to the one the backend projects.
 *
 * A VZTAH is concept-backed and keyed by its own concept IRI — pass that IRI as `source` and ignore
 * `target`. A SUBCLASS_OF / EXACT_MATCH link is a bare triple keyed by `edge|KIND|source|target`,
 * where `source` is the CHILD (the subclass) and `target` the parent.
 */
export function diagramEdgeId(
  kind: DiagramEdgeKind,
  source: string,
  target?: string,
): string {
  if (kind === 'VZTAH') return conceptIri(source)
  if (!target) throw new Error(`diagramEdgeId: ${kind} requires a target`)
  return ['edge', kind, conceptIri(source), conceptIri(target)].join('|')
}
```

```ts
// the user drags zaměstnanec ⊐ osoba onto the canvas
const id = diagramEdgeId('SUBCLASS_OF', childNode.id, parentNode.id)
// → "edge|SUBCLASS_OF|https://…/pojem/zamestnanec|https://…/pojem/osoba"

edges.push({ id, edgeKind: 'SUBCLASS_OF', source: childNode.id, target: parentNode.id })

// `broaderConcept` is a FULL REPLACE of the child's superclasses — never just the new one.
// `existingBroader` is the child's CURRENT parent set: its staged overlay if it has one,
// otherwise its asserted `nadřazená-třída` from the ontology detail. It must include parents
// that are NOT on this canvas — they are still real, and omitting them deletes them at Převzít.
const existingBroader = stagedOverlay?.broaderConcept ?? childConcept['nadřazená-třída'] ?? []
overlays.push({ conceptIri: childNode.id, broaderConcept: [...existingBroader, parentIri] })
```

**Removing one parent is the same call with a filter, not `[]`.** `broaderConcept: []` means *clear
every superclass* — correct only when the user removed the last one:

```ts
overlays.push({ conceptIri: childNode.id,
                broaderConcept: existingBroader.filter(p => p !== parentIri) })
```

Do not source `existingBroader` from the canvas's own edges: it only sees parents that were placed,
so a class with an off-canvas parent would silently lose it. The diagram read does not carry the
parent set either — `DiagramNodeData` has no `broaderConcept`, by design, since the client already
holds the ontology detail and duplicating it on the hot read path would only create a second version
to disagree with.

**`edgeKind`, `source` and `target` are an optional cross-check, not a second way to key the edge.** When you send them, the server recomputes the id and returns **400** if it disagrees — catching a hand-built or stale id at the boundary instead of persisting a row that never renders. Send them when you mint an id; omit them when echoing one we gave you. They are ignored for a `VZTAH`, whose endpoints are its `rdfs:domain`/`rdfs:range` and encode nothing about its id.

**Membership and overlays stay independent.** The `edges[]` entry says the link is *on the canvas*; the `overlays[]` entry stages the *RDF*. For a hierarchy or equivalence edge the two are genuinely separable: **the `edges[]` entry alone draws the edge**, immediately and on every later read, whether or not anything asserts the triple. An edge drawn with no assertion behind it comes back with `pending: false` and no staged edit — it is on the canvas and changes nothing in RDF. Send the overlay in the same Save when you also mean to *assert* the triple; that is what makes it `pending: true` and what Převzít later writes.

**`edges` is canvas membership, exactly like `nodes` — echo back every edge you want to keep drawn.** An edge present is on the canvas; an edge omitted from a present `edges` array is taken off it. Removing an edge this way is **pure presentation**: the triple is untouched, so the edge can be re-added later by sending the row again. Taking a hierarchy edge off the canvas is *not* how you delete its `subClassOf` triple — that is an overlay carrying the concept's remaining parents, and the two are independent choices the client makes together.

**An edge that RDF asserts but nobody placed is not drawn.** Like a class that exists in the ontology but has not been dragged onto the canvas, it waits in the sidebar until the user adds it. This is what lets two classes sit on a canvas *without* the relationship between them — impossible while edges were drawn purely by projection.

**Membership decides existence; RDF and overlays only decorate.** For `SUBCLASS_OF` and `EXACT_MATCH` the row's key already carries the kind and both endpoints, so the row is the whole answer: it is drawn because you placed it, and live RDF ⊕ overlay only supply `pending` and `stale`. Neither a missing assertion nor an overlay that omits this target takes it off the canvas — **removal travels as the row's omission from `edges[]`, never as an overlay.** Two gates that used to work the other way (an unasserted edge dropped as orphaned; a sibling edge dropped because one overlay spoke for every edge leaving that concept) were removed in `aaa474a`; the second was silently discarding hierarchy edges that RDF fully asserted. See `.planning/diagram-hierarchy-edge-projection-FINDINGS.md`.

**Two things still override membership, and neither is content.** An edge is never orphaned on one end: if an endpoint class leaves the canvas, the edge is not drawn whatever its membership says. And a foreign concept is an edge *target*, never a *source* — its own triples belong to its owning graph. A `VZTAH` is the remaining exception to the paragraph above: its row key is just the relationship's IRI, so its endpoints are genuinely derived from the concept's `rdfs:domain`/`rdfs:range` and it stops being drawn when an overlay repoints it off-canvas.

`segments` is three-way, and independent of membership:

- **omitted / `null`** — keeps the stored routing. The entry is a membership statement and says nothing about geometry, so a client that does not manage routing cannot discard it by accident.
- **`[]`** — explicitly clears the routing to default.
- **a list** — sets the waypoints.

Repointing an endpoint drops the waypoints by design: the edge id embeds its endpoints, so geometry drawn for the old target cannot follow it to the new one. Waypoints are pure presentation — nothing derives them from RDF and nothing validates them against it.

### Overlays — staged structural edits

Each entry stages or updates **one concept's** structural diff. Persisted to `pending_edit_json`; not sent to RDF until Převzít.

**`conceptIri` addresses a *concept*, not a canvas node.** A VZTAH renders as an edge and a VLASTNOST as a row inside its class, and both are staged through this same field by their own IRI. The value is the full IRI, optionally `iri:`-prefixed. It is mandatory (`@NotBlank`); an entry without it is a **400**.

The overlay is **structural-only** — there is no `label`/`name` here. Label editing is done through the normal concept editor, not the diagram (a label change renames the concept IRI).

| Field | Applies to | Meaning |
|---|---|---|
| `conceptIri` | — | **required**; the concept being staged |
| `domain` | VZTAH, VLASTNOST | `rdfs:domain` (IRI) |
| `range` | VZTAH | `rdfs:range` (IRI) |
| `broaderConcept` | TRIDA | `subClassOf` list (IRIs) |
| `exactMatch` | any | `skos:exactMatch` list (IRIs) — op 3's "equivalent" |
| `convertToHierarchy` | VZTAH | op 6 marker: `{ addBroaderOn, broader }` — **both mandatory** |

`baseUpdatedAt` appears in **reads** (inside `pendingEdit`) but is **never sent on write** — the server stamps the stale-base fingerprint itself. Sending it is ignored.

**Discard = an entry carrying only `conceptIri`.** `{"conceptIri": "iri:…"}` clears that concept's overlay, reverting it to live content. `conceptIri` is addressing, not content, so it never counts toward emptiness.

**An explicitly-empty list is *not* a discard — it means "clear this predicate".** `{ "conceptIri": "iri:…", "broaderConcept": [] }` stages "remove all superclasses" (the flip op-2 A-side dropping its last broader) and materializes as a `subClassOf` clear.

**Dragging an edge endpoint is a concept edit** — repointing a relationship's arrow stages `range` on the VZTAH; dragging a property row into another class stages `domain` on the VLASTNOST:

```jsonc
// op 1 (swap direction, VZTAH):        { "conceptIri": "iri:…/rel", "domain": "…/A", "range": "…/B" }
// op 4/5 (property parent / domain):   { "conceptIri": "iri:…/prop", "domain": "…/OwningClass" }
// op 3 (subclass → equivalent, TRIDA): { "conceptIri": "iri:…/A", "broaderConcept": [], "exactMatch": ["…/B"] }
// op 2 (flip): two entries in the SAME overlays[] array —
//     { "conceptIri": "iri:…/A", "broaderConcept": [ …without B ] },
//     { "conceptIri": "iri:…/B", "broaderConcept": [ …, "…/A" ] }
// op 6 (rel → hierarchy, on the VZTAH):
//     { "conceptIri": "iri:…/rel", "convertToHierarchy": { "addBroaderOn": "…/A", "broader": "…/B" } }
```

`superProperty` and `superRelation` do not exist, along with the `SUB_PROPERTY`/`SUB_RELATION` edges: the diagram cannot stage a sub-property/sub-relation change, because it cannot render one for the user to see or undo. Use the normal concept editor.

### Version — the optimistic lock

**`version` is required — send back the one you rendered from.** Because membership is a full replace, a save built on a stale view would silently delete nodes another editor added. Echo the `version` from the `DiagramDto` this edit started from (the read, or the response of your own last save).

Every successful save advances the version and returns the **post-increment** value, so you can chain saves without re-reading. A freshly created canvas carries `version: 0` — echo what `POST …/create` returned. Omitting it is a **400** naming the field; it is declared required in the schema, so a generated client types it non-optional.

If another editor saved in the meantime the call returns **409** and **nothing is written** — staged overlays are left exactly as they were:

```jsonc
{ "success": false, "errorCode": "DIAGRAM_VERSION_CONFLICT", "data": null,
  "message": "Diagram byl mezitím uložen jiným editorem; načtěte jej znovu a uložte změny znovu." }
```

Reload the diagram and re-apply.

### Validation errors (400)

`message` is the fixed prefix `Neplatná data v požadavku: ` followed by the field path — match on the path, never on the whole string. Several failing fields join with `; `. Every 400 is **atomic** — nothing is written and the staged set is unchanged.

| Body | `message` |
|---|---|
| overlay entry with no `conceptIri` | `Neplatná data v požadavku: overlays[0].conceptIri: nesmí být prázdná` |
| `convertToHierarchy` missing `broader` | `Neplatná data v požadavku: overlays[0].convertToHierarchy.broader: nesmí být prázdná` |
| `convertToHierarchy` missing `addBroaderOn` | `Neplatná data v požadavku: overlays[0].convertToHierarchy.addBroaderOn: nesmí být prázdná` |

An edge id that cannot key a membership row is also a 400 — see *Edges — explicit canvas membership*:

```jsonc
// a bare ReactFlow uuid: neither a composite id nor a concept IRI
{ "success": false, "data": null,
  "message": "Hranu reactflow__edge-a3f9c1b2 nelze uložit: identifikátor musí být složený id hrany (edge|DRUH|zdroj|cíl) nebo IRI pojmu." }

// a composite id that does not match the edgeKind/source/target sent alongside it
{ "success": false, "data": null,
  "message": "Hranu edge|SUBCLASS_OF|…|… nelze uložit: identifikátor neodpovídá zadaným koncovým bodům." }
```

A concept IRI from another ontology in a **written** position — an overlay `conceptIri`, its `domain`, or `convertToHierarchy.addBroaderOn` — is also a 400 (a foreign node id, `range`, `broaderConcept`, `exactMatch` or `convertToHierarchy.broader` is accepted):

```jsonc
{ "success": false, "data": null,
  "message": "Pojem https://…/a3791---registr-vysokých-škol/pojem/elektronická-adresa nepatří do slovníku tohoto diagramu." }
```

An overlay field the concept's type cannot hold is also a 400, since materializing it would drop the field while reporting success — or, for `convertToHierarchy`, delete a concept that is not a VZTAH. A TRIDA holds `broaderConcept` and `exactMatch`; a VLASTNOST `domain` and `exactMatch`; a VZTAH `domain`, `range`, `exactMatch` and `convertToHierarchy`. The same check re-runs at materialize (`VALIDATION`, overlay retained):

```jsonc
{ "success": false, "data": null,
  "message": "Pojem https://…/pojem/má-adresu typu VZTAH nemůže v diagramu nést broaderConcept." }
```

### `DIAGRAM_CONTENT_UNAVAILABLE` (HTTP 502) — the read could not reach the ontology's graph

`GET …/detail` could not read the diagram's **own** graph, so there is no content to assemble. Nothing was written and nothing is lost — **retry**, unlike the read-back failure below.

```jsonc
{
  "success": false,
  "errorCode": "DIAGRAM_CONTENT_UNAVAILABLE",
  "message": "Obsah diagramu se nepodařilo načíst."   // a 5xx carries the code's fixed text
}
```

The same unreachable Fuseki returns **502 on both the read and the save** — one upstream failure, one status. The two codes stay distinct only because the advice differs: retry here, reload there. A *foreign* graph failing does **not** produce this; it degrades those nodes to `unavailable` and returns 200.

### `DIAGRAM_SAVED_READBACK_FAILED` (HTTP 502) — the write succeeded, the render data did not

A diagram write is pure Postgres; the concept content in the response is then read from Fuseki. The two are deliberately **not** in one transaction — the fetch is an HTTP call that can take tens of seconds, and holding a DB connection across it would let a slow Fuseki exhaust the pool and stall unrelated endpoints. It would also discard a perfectly good layout write because a *read* failed.

The consequence is a failure mode with no equivalent before: the write is **committed and durable**, but the response body cannot be assembled.

```jsonc
{
  "success": false,
  "errorCode": "DIAGRAM_SAVED_READBACK_FAILED",
  "message": "Diagram byl uložen, ale nepodařilo se jej znovu načíst.",   // a 5xx carries the code's fixed text
  "data": { "version": 16 }        // the version AFTER the committed write
}
```

**Do not retry the write.** The save already happened and the version has advanced; re-sending it with the version you held would be stale and return **409**. Either re-issue `GET …/detail` to render the current state, or continue from the `version` in `data` if you want to save again without that read first. Treat it as "saved, but I can't show you the result yet" — never as "the save failed".

This is the one status where a `success: false` response still means the write landed, which is why it has its own code instead of a generic 500.

## Materialize — `POST /api/diagram/{ontologySlug}/{diagramId}/materialize` → `MaterializeResultDto`

Applies every staged change. One entry per staged **change** (a change may span two concepts). Per-change partial-ok; a two-concept change (flip, rel→hierarchy) is all-or-nothing. Staged edits are deleted on success, so `pendingEdits[]` empties.

**Canvas membership is irrelevant here.** Every staged edit materializes, including one whose concept is not on the canvas — the user staged it, and hiding a box is not a decision to abandon the edit.

```jsonc
{
  "materialized": [
    { "conceptIri": "https://…/je-zamestnan-u", "op": "SWAP_DIRECTION" }
  ],
  "failed": [
    { "conceptIri": "https://…/organizace", "op": "SWAP_DIRECTION",
      "error": "VALIDATION", "message": "range must be a class", "status": 400 }
      // change kept staged; user fixes and re-runs Převzít
  ],
  "skippedStale": [
    { "conceptIri": "https://…/deleted-x" }   // concept gone; change un-applyable
  ]
}
```

**Every entry is keyed by `conceptIri`** — the same identity `pendingEdits[]` uses, so a result row maps straight onto the staged edit it came from. There is no `nodeId`: a staged edit need not have a canvas node at all.

`op` ∈ `SWAP_DIRECTION` · `CHANGE_HIERARCHY_TYPE` · `CHANGE_PROPERTY_PARENT` · `CHANGE_RELATIONSHIP_END` · `CONVERT_TO_HIERARCHY`. `CHANGE_RELATIONSHIP_END` is one end (`domain` or `range`) of a VZTAH repointed; `CHANGE_PROPERTY_PARENT` is a VLASTNOST's `domain`. (Setting a domainless property's domain and repointing an existing one both report as `CHANGE_PROPERTY_PARENT` — indistinguishable from the overlay.)

**Flip (op 2) materializes as two independent edits.** Reversing a hierarchy (B⊐A → A⊐B) is staged as a `broaderConcept` overlay on *both* concepts; each materializes independently as a `CHANGE_HIERARCHY_TYPE`. There is no atomic two-node flip unit — neither half corrupts RDF on its own, and a half-applied flip is reported per-concept in `failed` for the user to re-run. Only `CONVERT_TO_HIERARCHY` (op 6) is a genuinely gated two-call unit.

**Error cases the FE handles.** `error` is a closed enum (`DiagramFailureCode`), so a generated client gets a union type rather than a bare `String`; `status` is derived from it and the two can never disagree. The wire values are unchanged:

- `error: "VALIDATION"` (HTTP 400) — the concept edit failed validation, or the overlay sets a field the concept's type cannot hold; overlay retained, fix and retry.
- `error: "STALE_BASE"` (HTTP 409) — the underlying concept was edited (via normal `/api/concept`) since the overlay was staged. Overlay retained. **See the recovery rule below.**
- `error: "CASCADE_CONFLICT"` (HTTP 409) — op 6 (rel→hierarchy) blocked because another concept's domain/range points at the VZTAH (deleting it would cascade); surface and let the user resolve.
- `error: "FOREIGN_CONCEPT"` (HTTP 400) — a concept IRI in the change belongs to a different ontology than the diagram's own (the concept itself, its `domain`, or op 6's `addBroaderOn`). The diagram may only write its own ontology's concepts; a legitimate client never produces this.
- `error: "FORBIDDEN"` (HTTP 403) — the caller owns the ontology but may not edit this concept; `message` is `"Nemáte oprávnění upravit tento pojem."`.
- `error: "ERROR"` (HTTP 500) — an unexpected server-side failure; overlay retained. `message` is always the generic `"Nastala neočekávaná chyba."` — the underlying cause is server-logged, never returned, so the FE should show it as-is and not try to parse it.
- `skippedStale` — the referenced concept no longer exists; offer remove-or-recreate.

**A change whose overlay is already gone is reported nowhere.** If the staged edit vanishes between the work-list read and its own transaction — a retried Převzít, a concurrent Save that discarded it, or op 6 deleting the concept — nothing was written, so the concept appears in *none* of the three arrays. Sum the arrays and you may get fewer entries than `pendingEdits[]` held; that is the expected shape, not a lost result. It is never reported as `materialized`, which would claim a change that never happened.

### `DIAGRAM_EDIT_CONFLICT` (HTTP 409) — another diagram stages the same concept

Staged edits are **per diagram**, so two canvases of one ontology can hold competing intent for one concept. Materializing either would move that concept's `updatedAt` — the fingerprint the other's edit is pinned to — so the sibling would afterwards fail `STALE_BASE` one concept at a time. Materialize therefore checks first and refuses, **before writing anything**:

```jsonc
{ "success": false, "errorCode": "DIAGRAM_EDIT_CONFLICT",
  "message": "Některé změny kolidují se změnami rozpracovanými v jiném diagramu.",
  "data": { "conflicts": [
      { "conceptIri": "https://…/pojem/je-zamestnan-u",
        "label": { "cs": "je zaměstnán u" },
        "mine":   { "range": "https://…/pojem/osoba" },
        "theirs": [ { "diagramId": 4, "diagramName": "Pohled HR",
                      "pendingEdit": { "range": "https://…/pojem/organizace" } } ] } ] } }
```

**A conflict is "the same concept staged on both", not "staged with different values."** Identical values still conflict, for the reason above — do not filter the report client-side by comparing them.

**Nothing was written.** Both sides' staged work is exactly as it was, so the call is safe to repeat once the user chooses.

**Resolving** — re-call naming the **winner**:

| `POST …/materialize?onConflict=` | Effect |
|---|---|
| *(omitted)* | Detect and refuse with the report above. The only safe default. |
| `ACCEPT_MINE` | **This** diagram wins: drop every other diagram's conflicting edits, then materialize this one. |
| `ACCEPT_THEIRS` + `winnerDiagramId=<id>` | The **named** diagram wins: drop the conflicting edits here and on every other diagram, then materialize the winner. |

A resolution names one winner, never a side to discard — a conflict can span more than two canvases, and "discard theirs" has no single meaning once three diagrams stage the same concept. Every loser is cleared in the same pass, including canvases the caller never named, so one decision settles the whole collision rather than one round trip per sibling.

**`ACCEPT_THEIRS` materializes the winner, not the diagram in the path.** Leaving the chosen edit merely staged would push the conflict onto a canvas the user may never return to.

`winnerDiagramId` is required by `ACCEPT_THEIRS` and rejected with `ACCEPT_MINE`. It must name a diagram that appears in the conflict report; anything else is **400** (`DIAGRAM_CONFLICT_RESOLUTION_INVALID`), since re-sending it cannot succeed. Reaching another canvas is allowed because every diagram in the conflict set belongs to the ontology the caller already owns — and the set is re-read server-side, never trusted from the request.

**Only the contested concepts are discarded** — every canvas's unrelated staged work survives.

### Recovering from `STALE_BASE` — discard, then re-stage

> ⚠️ **Re-sending the same overlay values does not clear a `STALE_BASE`.** The stale-base fingerprint is stamped when an overlay **comes into existence** on a row and is never refreshed while it stays staged — that is what stops a concurrent concept edit from being silently absorbed. Re-sending identical values leaves the old fingerprint in place and 409s again.
>
> **The recovery is two saves:** first an all-null entry for that `conceptIri` (discard), then the entry with the values again. The discard resets the row, so the re-stage takes a fresh fingerprint and materialize succeeds.

A stale node still appears in reads with `"stale": true` and its overlay intact, so the user can see what is pending on a concept that no longer exists:

```jsonc
{ "id": "iri:…/pojem/budova-má-definiční-bod", "type": "conceptNode",
  "position": { "x": 0.0, "y": 0.0 }, "collapsed": false,
  "data": { "iri": "…/pojem/budova-má-definiční-bod", "stale": true, "hasPendingEdits": true,
            "pendingEdit": { "range": "…/pojem/parcela", "baseUpdatedAt": "2026-08-15T15:09:01.331737",
                             "domain": null, "broaderConcept": null, "exactMatch": null,
                             "convertToHierarchy": null },
            "properties": [] } }
```

## Generated types

`DiagramLayoutDto.required` is `["nodes", "version"]` — **`overlays` is optional**, so a generated client types it nullable and existing call sites keep compiling. `DiagramLayoutOverlay.required` is `["conceptIri"]`; `DiagramLayoutOverlayConvertToHierarchy.required` is `["addBroaderOn", "broader"]`.

**Everything added for many-diagrams is optional in the schema, deliberately.** `DiagramCreateDto.name` carries no `@NotBlank`/`@NotNull` (only `@Size(max = 255)`), so a generated client types it nullable and existing call sites keep compiling. (`required` is derived from bean validation alone — a `@NotBlank`/`@NotNull` on a new field would make it non-optional in the generated client and break every current caller.) `DiagramDto.diagramId`/`name` and `SearchResultDto.diagramId` are response-side, so they never affect a request type.

---

*ISMD Tool · diagram layer · FE / REST contract · many diagrams per ontology · one write endpoint · full-replace layout, additive overlays · structural-only overlay, per diagram · foreign concepts referenced, never written · per-change partial-ok materialize*