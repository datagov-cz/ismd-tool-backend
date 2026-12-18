# Database Schema Documentation

## Overview

**Database**: PostgreSQL
**Schema Name**: `ismd_schema`
**DDL Management**: Liquibase (`db/changelog/`); Hibernate runs `ddl-auto=validate` on every profile, so an entity/schema mismatch fails startup rather than altering the database
**Auditing**: Enabled via JPA Auditing
**Application**: ISMD Tool Backend - Ontology and Semantic Data Management System

> **Coverage note.** The table definitions below cover `ontologies`, `concepts`, `comments`,
> `validation_reports`, the four diagram tables, `rename_event`, `delete_audit`, `publication`,
> `publication_file` and `rdf_migration_log`. `outbox_entry` and `nkd_concept_snapshots` are
> documented in [`PG_TDB2_CONSISTENCY.md`](./PG_TDB2_CONSISTENCY.md) and
> [`NKD_LOCAL_COPY_SNAPSHOT.md`](./NKD_LOCAL_COPY_SNAPSHOT.md).

---

## Entity-Relationship Diagram

```
┌─────────────────────────┐
│  ontologies             │
├─────────────────────────┤
│ PK id (BIGINT)          │
│ UK slug (VARCHAR)       │
│ UK graph_name           │
│    user_id              │
│    is_published         │
│    last_validation_*    │
│    revision             │
│    created_at           │
│    updated_at           │
└──────────┬──────────────┘
           │
           │ 1:N (CASCADE ALL)
           │
           ▼
┌─────────────────────────────┐
│  concepts                   │
├─────────────────────────────┤
│ PK id (BIGINT)              │
│ UK slug (VARCHAR)           │
│ UK concept_iri (VARCHAR)    │
│    concept_name             │
│    concept_type (ENUM)      │
│    graph_name               │
│    user_id                  │
│    is_published             │
│    in_tezaurus (DEPRECATED) │
│    revision                 │
│ FK ontology_metadata_id     │
│    created_at               │
│    updated_at               │
└─────────────────────────────┘

┌─────────────────────────┐        ┌──────────────────────────────┐
│  comments               │        │  validation_reports          │
├─────────────────────────┤        ├──────────────────────────────┤
│ PK id (BIGINT)          │        │ PK id (BIGINT)               │
│    comment              │        │    user_id                   │
│    user_id              │        │    ontology_metadata_id      │
│ FK ontology_metadata_id │        │    timestamp                 │
│ FK concept_metadata_id  │        │    results_json (TEXT)       │
│    posted_time          │        │    ontology_iri (TEXT)       │
└─────────────────────────┘        └──────────────────────────────┘
```

---

## Table Definitions

### 1. `ontologies`

**Purpose**: Stores metadata for ontology definitions (vocabularies/semantic models)

**Entity Class**: `com.dia.ismdtoolbackend.entity.OntologyMetadataEntity`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `slug` | VARCHAR(255) | NOT NULL, UNIQUE | URL-friendly identifier |
| `graph_name` | VARCHAR(255) | UNIQUE (`uq_ontologies_graph_name`) | RDF graph IRI; one vocabulary per graph |
| `user_id` | VARCHAR(255) | | Owner's user ID |
| `is_published` | BOOLEAN | | Publication status |
| `last_validation_status` | VARCHAR(50) | | `VALIDATED` / `SKIPPED_UNAVAILABLE` / `FAILED` (`OntologyValidationStatus`) |
| `last_validation_at` | TIMESTAMP WITH TIME ZONE | | When the last validation ran |
| `revision` | BIGINT | NOT NULL, DEFAULT 0 | Edit revision; raised only by `incrementRevision`, never by a save. An edit sent with an older revision is refused (409) |
| `created_at` | TIMESTAMP | NOT NULL, NOT UPDATABLE | Creation timestamp (auto-managed) |
| `updated_at` | TIMESTAMP | | Last modification timestamp (auto-managed) |

**Indexes**:
- Primary key on `id`
- Unique index on `slug`
- `uq_ontologies_graph_name` UNIQUE on `graph_name` (changeset `029`; its index replaces `idx_ontologies_graph_name` from `011`)

**Relationships**:
- **One-to-Many** with `concepts` (CASCADE ALL, orphan removal enabled)

**Repository**: `OntologyMetadataRepository`

**Query Methods** (main ones):
- `findBySlug(String slug)`
- `findByGraphName(String graphName)`, `findAllByGraphNameIn(List<String> graphNames)`, `findAllGraphNames()`
- `findForList(...)`, `findForListByUpdated(...)` — vocabulary list
- `searchByText(...)`, `searchByTextUnpublished(...)` and their `count…` variants — native full-text search
- `findWithLockById(Long id)` — `SELECT … FOR UPDATE`
- `findRevisionById(Long id)`, `incrementRevision(Long id)`
- `existsByIdAndGraphName(Long id, String graphName)`

---

### 2. `concepts`

**Purpose**: Stores metadata for semantic concepts (classes, properties, relationships) within ontologies

**Entity Class**: `com.dia.ismdtoolbackend.entity.ConceptMetadataEntity`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `slug` | VARCHAR(255) | NOT NULL, UNIQUE | URL-friendly identifier |
| `concept_iri` | VARCHAR(255) | UNIQUE | Full IRI of the concept |
| `concept_name` | VARCHAR(255) | | Human-readable name |
| `concept_type` | VARCHAR(50) (ENUM) | | Type: TRIDA/VLASTNOST/VZTAH/KONCEPT |
| `graph_name` | VARCHAR(255) | | RDF graph IRI |
| `user_id` | VARCHAR(255) | | Owner's user ID |
| `is_published` | BOOLEAN | | The concept's own IRI exists in NKD (set at upload), i.e. it is a working copy of a published NKD resource; drives visibility/search and the working-copy deviation check |
| `in_tezaurus` | BOOLEAN | | **DEPRECATED** (changeset `033` remark): not mapped by the entity, never read or written; kept so the previous app version runs, to be dropped. Tezaurus is the vocabulary's OFN type in RDF |
| `revision` | BIGINT | NOT NULL, DEFAULT 0 | Edit revision; raised only by `incrementRevision`, never by a save. An edit sent with an older revision is refused (409) |
| `ontology_metadata_id` | BIGINT | FK, NOT NULL | Reference to parent ontology |
| `created_at` | TIMESTAMP | NOT NULL, NOT UPDATABLE | Creation timestamp (auto-managed) |
| `updated_at` | TIMESTAMP | | Last modification timestamp (auto-managed) |

**Indexes**:
- Primary key on `id`
- Unique indexes on `slug` and `concept_iri`
- `idx_concepts_graph_name` on `graph_name` (changeset `011`)
- `idx_concepts_ontology_metadata_id` on `ontology_metadata_id` (changeset `026`)

**Foreign Keys**:
- `fk_concepts_ontology_metadata`: `ontology_metadata_id` → `ontologies(id)` (NOT NULL, LAZY fetch)

**Enum Values** (`concept_type`):
- `TRIDA` - Class/Entity type (Czech: "třída")
- `VLASTNOST` - Property/Attribute type (Czech: "vlastnost")
- `VZTAH` - Relationship type (Czech: "vztah")
- `KONCEPT` - Plain concept with no OFN role (Czech: "koncept")

**Repository**: `ConceptMetadataRepository`

**Query Methods** (main ones):
- `findByConceptIri(String conceptIri)`, `findByConceptIriIn(List<String> conceptIris)`
- `findByGraphNameAndConceptIriIn(String graphName, List<String> conceptIris)`
- `findBySlug(String slug)`
- `findByGraphName(String graphName)`, `countByGraphName(String graphName)`
- `findByOntologyMetadataId(Long ontologyMetadataId)`
- `findStoredUpdatedAt(Long ontologyId)`
- `searchByText(...)`, `searchByTextUnpublished(...)` and their `count…` variants — native full-text search
- `findWithLockById(Long id)` — `SELECT … FOR UPDATE`
- `findRevisionById(Long id)`, `incrementRevision(Long id)`

---

### 3. `comments`

**Purpose**: Stores user comments on ontologies and concepts

**Entity Class**: `com.dia.ismdtoolbackend.entity.CommentEntity`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `comment` | VARCHAR(255) | | Comment content |
| `user_id` | VARCHAR(255) | | Author's user ID |
| `ontology_metadata_id` | BIGINT | FK → `ontologies(id)` ON DELETE CASCADE | Commented ontology |
| `concept_metadata_id` | BIGINT | FK → `concepts(id)` ON DELETE CASCADE | Commented concept |
| `posted_time` | TIMESTAMP | | When comment was posted |

**Indexes**:
- Primary key on `id`
- `idx_comments_ontology_metadata_id`, `idx_comments_concept_metadata_id`

**Note**: Exactly one of `ontology_metadata_id` / `concept_metadata_id` is set (enforced at post time). Linking by the metadata row's stable id (changeset `010`) means a deleted ontology's or concept's comments are purged by the FK cascade, and survive a concept IRI change on rename.

**Repository**: `CommentRepository`

**Query Methods**:
- `findByOntologyMetadataId(Long ontologyMetadataId)`, `countByOntologyMetadataId(Long ontologyMetadataId)`
- `findByConceptMetadataId(Long conceptMetadataId)`

---

### 4. `validation_reports`

**Purpose**: Stores SHACL/SKOS validation results for ontologies

**Entity Class**: `com.dia.ismdtoolbackend.entity.ValidationReportEntity`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK (manual) | Report identifier |
| `user_id` | VARCHAR | | User who requested validation |
| `ontology_metadata_id` | BIGINT | | Reference to ontology (soft) |
| `timestamp` | TIMESTAMP WITH TIME ZONE | | When validation was performed |
| `results_json` | TEXT | | JSON-serialized validation results |
| `ontology_iri` | TEXT | | IRI of validated ontology |

**Indexes**:
- Primary key on `id`

**Special Features**:
- Manual ID assignment (not auto-generated)
- JSON serialization/deserialization for complex validation results using Jackson ObjectMapper
- No formal FK relationship (soft reference for flexibility)

**Repository**: `ValidationReportRepository`

**Query Methods**:
- `findByOntologyMetadataId(Long id)`

---

### 5. `diagrams`

**Purpose**: A ReactFlow canvas — presentation data only (viewport + the node/edge children). **An ontology may have many**, each a differently-scoped view. Never stores concept content; nodes reference concepts by IRI and are joined to live PG/RDF on read.

**Entity Class**: `com.dia.ismdtoolbackend.entity.DiagramEntity`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `ontology_metadata_id` | BIGINT | NOT NULL, FK → `ontologies(id)` ON DELETE CASCADE | The ontology this canvas visualizes — also its **only ownership record** |
| `name` | VARCHAR(255) | NOT NULL | User-facing name; unique within the ontology |
| `iri_id` | UUID | NOT NULL, UNIQUE (`uq_diagrams_iri_id`), DEFAULT `gen_random_uuid()`, not updatable | Stable id for the diagram's published IRI; survives diagram and ontology renames (changeset `027`) |
| `viewport_x` | DOUBLE PRECISION | | Saved pan X; null until first save |
| `viewport_y` | DOUBLE PRECISION | | Saved pan Y |
| `viewport_zoom` | DOUBLE PRECISION | | Saved zoom |
| `version` | BIGINT | NOT NULL, DEFAULT 0 | `@Version` optimistic lock for concurrent layout saves |
| `created_at` | TIMESTAMP | NOT NULL | Creation time |
| `updated_at` | TIMESTAMP | | Last modification |

**Indexes / Constraints**:
- Primary key on `id`
- `uq_diagrams_ontology_name` UNIQUE on `(ontology_metadata_id, name)` — names identify a canvas to the user, so they must be distinguishable within an ontology (but two ontologies may each have a "Hlavní diagram")
- `idx_diagrams_ontology_metadata` on `ontology_metadata_id`
- ⚠ `uq_diagrams_ontology_metadata` (UNIQUE on `ontology_metadata_id`) was **dropped** by changeset `021` — that constraint *was* the one-diagram-per-ontology rule

**Notes**:
- **No owner column.** A diagram belongs to whoever owns its ontology, reached through the NOT NULL FK; write paths authorize with `belongsToUserBySlug` against the ontology. A denormalized `user_id` existed until changeset `015` dropped it as unused.
- The row is created **only by an explicit `POST …/create`**, never by a read. Both read paths (`GET …/list`, `GET …/{id}/detail`) are strictly read-only, so a non-owner opening someone else's ontology cannot bring one into existence.
- `@Version` only bumps when a `diagrams` column changes, so the save path must call `touch()` (or take `OPTIMISTIC_FORCE_INCREMENT`) when only child nodes/edges changed.

**Repository**: `DiagramRepository`

---

### 6. `diagram_nodes`

**Purpose**: One node on the canvas — **layout only**. Staged structural edits live in their own table (§8); a node row says nothing but "this concept is a box here".

**Entity Class**: `com.dia.ismdtoolbackend.entity.DiagramNodeEntity`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `diagram_id` | BIGINT | NOT NULL, FK → `diagrams(id)` ON DELETE CASCADE | Owning diagram |
| `backing` | VARCHAR(50) | NOT NULL | Node kind; `ISMD_CONCEPT` (every node references a materialized concept) |
| `concept_iri` | VARCHAR(1024) | NOT NULL | The concept this node renders |
| `pos_x` / `pos_y` | DOUBLE PRECISION | NOT NULL | Canvas position |
| `collapsed` | BOOLEAN | NOT NULL | Group collapse state |
| `parent_node_id` | BIGINT | | Grouping parent (nullable) |
| `visible_properties_json` | TEXT | | Serialized IRI list: the VLASTNOST rows this class cell last rendered. Rows are derived from each property's domain; the list only keeps a deleted property visible as a stale row |
| `hidden_properties_json` | TEXT | | Serialized IRI list: the VLASTNOSTi removed from this class cell (layout only). Changeset `031`, guarded by a `columnExists` precondition |
| `is_foreign` | BOOLEAN | NOT NULL, DEFAULT FALSE | This node references a concept **outside** the diagram's ontology graph — placed for context and rendered read-only. Verified both ways on write: a foreign IRI is accepted only with this set, and setting it on an own-graph concept is a 400 |

**Indexes / Constraints**:
- Primary key on `id`
- `idx_diagram_nodes_diagram_id` on `diagram_id`
- `uq_diagram_nodes_diagram_concept` UNIQUE on (`diagram_id`, `concept_iri`) — plain, not partial (changeset `014`)
- `idx_diagram_nodes_concept_iri` on `concept_iri` — the concept→diagrams usage lookup (changeset `022`)
- `ck_diagram_nodes_backing_content` CHECK — `backing = 'ISMD_CONCEPT' AND concept_iri IS NOT NULL`

**Notes**:
- `hidden` was dropped by changeset `016`; `pending_edit_json` by changeset `020` (its contents moved to `diagram_pending_edits`, §8).

**Repository**: `DiagramNodeRepository`

---

### 7. `diagram_edges`

**Purpose**: Edge **waypoints** — the FE-only routing geometry of a diagram edge, and nothing else. An edge's existence, endpoints and kind are **projections** recomputed from live concept RDF (⊕ overlay) on every read, so they are deliberately not stored: a persisted endpoint would duplicate a projection and could silently contradict it. A row exists only for an edge the user has actually routed by hand.

**Entity Class**: `com.dia.ismdtoolbackend.entity.DiagramEdgeEntity`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `diagram_id` | BIGINT | NOT NULL, FK → `diagrams(id)` ON DELETE CASCADE | Owning diagram |
| `edge_key` | TEXT (Postgres; VARCHAR(2048) on H2) | NOT NULL, UNIQUE with `diagram_id` | Projected edge id these waypoints belong to: a VZTAH's concept IRI, or `edge\|KIND\|source\|target` for a hierarchy/equivalence link |
| `segments_json` | TEXT | | Serialized waypoint list; null when the edge uses default routing |
| `last_known_source` / `last_known_target` | VARCHAR(1024) | | Endpoint IRIs as last projected; read only when the backing concept is deleted, so a deleted relationship still has two ends to render between (changeset `023`) |

**Indexes**:
- Primary key on `id`
- `idx_diagram_edges_diagram_id`
- `uq_diagram_edges_diagram_edge_key` UNIQUE on `(diagram_id, md5(edge_key))` — hashed because two full IRIs can exceed the btree size limit (plain `(diagram_id, edge_key)` on H2)
- `idx_diagram_edges_edge_key` on `md5(edge_key)` — the usage lookup; `DiagramRepository.findConceptUsage` repeats `md5(edge_key) = md5(:iri)` to hit it (changeset `022`, Postgres only)

**Orphan rows are harmless by design.** Deleting a node does not cascade to waypoints — there are no endpoint FKs to match on. A row whose edge no longer projects simply finds no match on read and is cleared by the next Save, which full-replaces the set.

**Repository**: `DiagramEdgeRepository`

---

### 8. `diagram_pending_edits`

**Purpose**: One staged, uncommitted structural edit to a real concept — **staged RDF intent, nothing visual**. Applied to RDF by Převzít, which then deletes the row. Split out of `diagram_nodes` by changeset `020` so that staging an edit no longer pins its concept to the canvas.

**Entity Class**: `com.dia.ismdtoolbackend.entity.DiagramPendingEditEntity`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `diagram_id` | BIGINT | NOT NULL, FK → `diagrams(id)` ON DELETE CASCADE | The canvas that staged this edit |
| `ontology_metadata_id` | BIGINT | NOT NULL, FK → `ontologies(id)` ON DELETE CASCADE | The diagram's ontology, denormalized — the scope check and the sibling-conflict join key |
| `concept_iri` | VARCHAR(1024) | NOT NULL | The concept being staged (need not be on the canvas) |
| `pending_edit_json` | VARCHAR (unbounded) | NOT NULL | Serialized `DiagramPendingEdit`. NOT NULL: a row exists only while there is an edit, so discarding deletes it rather than blanking it |
| `base_updated_at` | TIMESTAMP | | The target concept's `updated_at` at stage time — the STALE_BASE fingerprint. Server-stamped, never accepted on write |
| `created_at` | TIMESTAMP | NOT NULL | Creation time |
| `updated_at` | TIMESTAMP | | Last modification |

**Indexes / Constraints**:
- Primary key on `id`
- `uq_diagram_pending_edits_diagram_concept` UNIQUE on (`diagram_id`, `concept_iri`) — one staged edit per concept **per diagram**
- `idx_diagram_pending_edits_ontology`, `idx_diagram_pending_edits_diagram`

**Notes**:
- **Scoped to the diagram, not the ontology.** Each canvas stages independently, so two diagrams of one ontology may hold competing edits on the same concept — the state cross-diagram conflict detection reports at Převzít. An ontology-scoped key (changeset `020`, superseded by `021`) made that collision unrepresentable: the two shared a row and one save silently overwrote the other.
- **No position columns.** A staged edit is independent of canvas membership; the concept it targets need never be drawn.

**Repository**: `DiagramPendingEditRepository`

**Related docs**: [`DIAGRAM_LAYER.md`](./DIAGRAM_LAYER.md) (architecture), [`DIAGRAM_LAYER_API.md`](./DIAGRAM_LAYER_API.md) (REST contract).

---

### 9. `rename_event`

**Purpose**: Append-only record of IRI changes made by a rename, written in the rename's transaction. One row per IRI a rename changed: a vocabulary rename writes one for the vocabulary and one per moved concept. No foreign keys — the rows outlive what they describe.

**Entity Class**: `com.dia.ismdtoolbackend.rename.RenameEvent`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `renamed_at` | TIMESTAMP WITH TIME ZONE | NOT NULL | When the rename happened |
| `actor_id` | VARCHAR(255) | NOT NULL | Keycloak `sub` of the user who renamed |
| `cause` | VARCHAR(32) | NOT NULL | `CONCEPT_RENAME` / `VOCABULARY_RENAME` |
| `entity_type` | VARCHAR(32) | NOT NULL | `VOCABULARY` / `CONCEPT` |
| `old_iri` / `new_iri` | VARCHAR(1024) | NOT NULL | IRI before and after |
| `old_name` / `new_name` | VARCHAR(1024) | | Czech name before and after |
| `ontology_id` | BIGINT | NOT NULL | Vocabulary the renamed entity belongs to (soft reference) |
| `graph_name` | VARCHAR(1024) | NOT NULL | Vocabulary graph after the rename |

**Indexes**: `idx_rename_event_old_iri`, `idx_rename_event_new_iri`, `idx_rename_event_renamed_at` (changeset `030`)

**Repository**: `RenameEventRepository`

---

### 10. `delete_audit`

**Purpose**: Append-only record of user deletes, written by `DeleteAuditWriter` in each delete's transaction. No foreign keys — the rows outlive what they describe.

**Entity Class**: `com.dia.ismdtoolbackend.audit.DeleteAuditEntry`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `deleted_at` | TIMESTAMP WITH TIME ZONE | NOT NULL | When the delete happened |
| `actor_id` | VARCHAR(255) | NOT NULL | Keycloak `sub` of the user who deleted |
| `actor_admin` | BOOLEAN | NOT NULL | Whether the actor deleted as admin |
| `entity_type` | VARCHAR(32) | NOT NULL | `ONTOLOGY` / `CONCEPT` / `LOCAL_COPY` / `COMMENT` / `DIAGRAM` |
| `entity_id` | BIGINT | NOT NULL | Id of the deleted row |
| `entity_iri` | VARCHAR(1024) | | Ontology graph, concept IRI or NKD IRI of a local copy; null for comments and diagrams |
| `entity_slug` | VARCHAR(255) | | |
| `entity_name` | VARCHAR(1024) | | |
| `graph_name` | VARCHAR(1024) | | Ontology graph the deleted entity belonged to |
| `parent_iri` | VARCHAR(1024) | | Concept owning a local copy, or concept a comment was on |
| `details` | TEXT | | JSON of what went with the delete (cascaded concepts, child counts) |

**Indexes**: `idx_delete_audit_deleted_at`, `idx_delete_audit_actor` (changeset `028`)

**Repository**: `DeleteAuditRepository`

---

### 11. `publication` / `publication_file`

**Purpose**: Audit trail and backup of the open-data publications (see [`DATA_EXPORT.md`](./DATA_EXPORT.md)). A publication row and its file rows are kept forever; file content only for the last `ismd.publication.retain-files` runs (default 30).

**Entity Classes**: `com.dia.ismdtoolbackend.publication.archive.PublicationEntity`, `PublicationFileEntity`

`publication`:

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `published_at` | TIMESTAMP WITH TIME ZONE | NOT NULL | Start of the run |
| `triggered_by` | VARCHAR(255) | NOT NULL | Who started it |
| `include_drafts` | BOOLEAN | NOT NULL | Whether drafts were included |
| `complete` | BOOLEAN | NOT NULL | |
| `vocabularies` / `diagrams` | INT | NOT NULL | Counts published |
| `context_url` | VARCHAR(1024) | NOT NULL | JSON-LD context URL |
| `status` | VARCHAR(16) | NOT NULL, DEFAULT `STORED` | `RUNNING` / `STORED` / `FAILED` (changeset `026`) |
| `error` | VARCHAR(1024) | | Why a FAILED run failed |

`publication_file`:

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | BIGINT | PK, AUTO_INCREMENT | Unique identifier |
| `publication_id` | BIGINT | NOT NULL, FK → `publication(id)` ON DELETE CASCADE | Owning run |
| `name` | VARCHAR(64) | NOT NULL, UNIQUE with `publication_id` | File name |
| `size` | BIGINT | NOT NULL | |
| `etag` | VARCHAR(80) | NOT NULL | |
| `content_gzip` | BYTEA | | gzip of the served file; null once the run is older than the retention |

**Repositories**: `PublicationRepository`, `PublicationFileRepository`

---

### 12. `rdf_migration_log`

**Purpose**: RDF (TDB2) changesets applied to every ISMD vocabulary graph, written by `RdfMigrationRunner` at startup. See `src/main/resources/db/rdf-changelog/README.md`.

**Entity Class**: `com.dia.ismdtoolbackend.rdfmigration.RdfMigrationEntity`

| Column | Type | Constraints | Description |
|--------|------|-------------|-------------|
| `id` | VARCHAR(255) | PK | Changeset file name without `.ru` |
| `checksum` | VARCHAR(64) | NOT NULL | SHA-256 of the changeset text; a changed applied file fails startup |
| `description` | VARCHAR(1024) | | |
| `applied_at` | TIMESTAMP | NOT NULL | |
| `graphs_processed` | INT | NOT NULL | |
| `execution_ms` | BIGINT | NOT NULL | |

**Repository**: `RdfMigrationRepository`

---

## Key Database Features

### Auditing

**Enabled on**: `ontologies`, `concepts`, `diagrams`, `diagram_pending_edits`, `nkd_concept_snapshots`

Auto-managed timestamp fields:
- `created_at` - Set once on creation (immutable via `@CreatedDate`)
- `updated_at` - Updated on every modification (via `@LastModifiedDate`)

**Configuration**:
- Annotation: `@EnableJpaAuditing`
- Listener: `@EntityListeners(AuditingEntityListener.class)`
- Configuration class: `JpaAuditingConfig`

### Cascade Behavior

**Ontology → Concepts**:
- `CascadeType.ALL` - All JPA operations cascade to child concepts
- `orphanRemoval = true` - Deleting an ontology automatically removes all associated concepts
- `FetchType.LAZY` - Concepts are loaded only when accessed

**Example**: When an ontology is deleted, all its concepts are automatically deleted from the database.

### Naming Conventions

- **Tables**: Lowercase plural with underscores (snake_case)
  - Examples: `ontologies`, `concepts`, `comments`, `validation_reports`
- **Columns**: Snake_case with descriptive names
  - Examples: `graph_name`, `user_id`, `is_published`, `created_at`
- **Booleans**: Prefixed with `is_`
  - Examples: `is_published`, `is_foreign`
- **IDs**: Suffixed with `_id`
  - Examples: `user_id`, `ontology_metadata_id`

### Multi-tenancy Pattern

**User Isolation**: Most entities include `user_id` field for ownership tracking

This enables:
- User-specific queries (e.g., "show me my ontologies")
- Access control (users can only modify their own resources)
- Admin override (admins can access/modify any resource)

### Soft vs Hard References

**Hard References** (Enforced FK constraints): see the Foreign Keys table below.

**Soft References** (No FK constraints):
- `validation_reports.ontology_metadata_id` - References ontologies by ID
- `validation_reports.ontology_iri` - References ontologies by IRI
- `rename_event.ontology_id`, `delete_audit.entity_id` - Audit rows that outlive what they describe

**Rationale**: Soft references provide flexibility for:
- Cross-system references (RDF IRIs may exist outside this database)
- Historical data preservation (audit rows remain after the entity is deleted)
- External validation services

---

## Constraints Summary

### Primary Keys

All entities use auto-generated identity strategy except:
- `validation_reports` - Manual ID assignment
- `rdf_migration_log` - String ID (changeset name)

**Strategy**: `@GeneratedValue(strategy = GenerationType.IDENTITY)`

### Unique Constraints

| Table | Column | Purpose |
|-------|--------|---------|
| `ontologies` | `slug` | URL-friendly unique identifier |
| `ontologies` | `graph_name` | One vocabulary per graph |
| `concepts` | `slug` | URL-friendly unique identifier |
| `concepts` | `concept_iri` | RDF IRI must be unique |
| `diagrams` | `(ontology_metadata_id, name)` | Distinguishable names within an ontology |
| `diagrams` | `iri_id` | Stable published-IRI id |
| `diagram_nodes` | `(diagram_id, concept_iri)` | One node per concept per diagram |
| `diagram_edges` | `(diagram_id, md5(edge_key))` | One waypoint row per edge per diagram |
| `diagram_pending_edits` | `(diagram_id, concept_iri)` | One staged edit per concept per diagram |
| `publication_file` | `(publication_id, name)` | One file per name per run |

### Foreign Keys

| Child Table | Column | Parent Table | Parent Column | Constraints |
|-------------|--------|--------------|---------------|-------------|
| `concepts` | `ontology_metadata_id` | `ontologies` | `id` | NOT NULL, CASCADE ALL (JPA), LAZY |
| `comments` | `ontology_metadata_id` | `ontologies` | `id` | ON DELETE CASCADE |
| `comments` | `concept_metadata_id` | `concepts` | `id` | ON DELETE CASCADE |
| `diagrams` | `ontology_metadata_id` | `ontologies` | `id` | NOT NULL, ON DELETE CASCADE |
| `diagram_nodes` | `diagram_id` | `diagrams` | `id` | NOT NULL, ON DELETE CASCADE |
| `diagram_edges` | `diagram_id` | `diagrams` | `id` | NOT NULL, ON DELETE CASCADE |
| `diagram_pending_edits` | `diagram_id` | `diagrams` | `id` | NOT NULL, ON DELETE CASCADE |
| `diagram_pending_edits` | `ontology_metadata_id` | `ontologies` | `id` | NOT NULL, ON DELETE CASCADE |
| `nkd_concept_snapshots` | `owning_concept_id` | `concepts` | `id` | NOT NULL |
| `publication_file` | `publication_id` | `publication` | `id` | NOT NULL, ON DELETE CASCADE |

### Not Null Constraints

| Table | Columns |
|-------|---------|
| `ontologies` | `slug`, `revision`, `created_at` |
| `concepts` | `slug`, `ontology_metadata_id`, `revision`, `created_at` |

---

## Data Storage Strategy

### Dual Storage Architecture

The application uses a **hybrid storage approach** combining relational and semantic databases:

#### 1. PostgreSQL (Relational Database)
**Purpose**: Stores metadata, access control, and application state

**Stored Data**:
- Ontology metadata (owner, publication status, timestamps)
- Concept metadata (type, name, slug)
- User comments and collaboration data
- Validation reports and results
- Access control information (user_id fields)

**Benefits**:
- Fast queries for filtering and access control
- ACID transactions
- Efficient joins and aggregations
- User-friendly queries for application logic

#### 2. Apache Jena TDB2 (RDF Triple Store)
**Purpose**: Stores full semantic/ontological data

**Stored Data**:
- Complete RDF triples for ontologies
- Semantic concept definitions (classes, properties, relationships)
- Ontology relationships and hierarchies
- Full SKOS/OWL vocabulary data
- Multi-language labels and descriptions

**Benefits**:
- Native RDF/SPARQL support
- Semantic reasoning capabilities
- Standards-compliant RDF storage
- Efficient graph traversal

#### Linking the Two Systems

**Graph Name**: The `graph_name` field in PostgreSQL tables contains the RDF graph IRI, which serves as the link to the triple store.

**IRIs**: Concept and ontology IRIs (`concept_iri`, `ontology_iri`) provide direct references to RDF resources.

**Workflow Example**:
1. User creates ontology → Metadata stored in `ontologies` table
2. RDF triples generated → Stored in Fuseki with `graph_name` as graph IRI
3. User queries ontology list → Fast PostgreSQL query on metadata
4. User views ontology details → Combined query: metadata from PostgreSQL + full RDF from Fuseki

---

## Repository Layer

### JPA Repositories

Repositories extend `JpaRepository<Entity, ID>` (the append-only `DeleteAuditRepository` and `RenameEventRepository` extend the narrower `Repository<Entity, Long>`) providing:
- Standard CRUD operations
- Pagination and sorting
- Custom query methods using Spring Data JPA naming conventions

### Custom Query Methods

Query methods follow Spring Data JPA conventions:
- `findBy...` - Single result or Optional
- `findAllBy...` - List of results
- Combined filters using `And`

**Examples**:
```java
// Find by single field
findBySlug(String slug)

// Find with multiple filters
findByGraphNameAndConceptIriIn(String graphName, List<String> conceptIris)

// Find by collection
findAllByGraphNameIn(List<String> graphNames)
```

---

## Database Configuration

### Connection Properties

**Configuration Source**: `application.properties` / `application-{profile}.properties`

**Key Properties** (deployed profiles; `application-local.properties` uses `jdbc:postgresql://localhost:5432/ismd_tool_db` with fixed local credentials):
```properties
spring.datasource.url=${POSTGRES_URL}
spring.datasource.username=${POSTGRES_USER}
spring.datasource.password=${POSTGRES_PASSWORD}
spring.jpa.hibernate.ddl-auto=validate
spring.jpa.properties.hibernate.default_schema=ismd_schema
spring.liquibase.change-log=classpath:db/changelog/db.changelog-master.yaml
spring.liquibase.default-schema=ismd_schema
```

### Hibernate Configuration

**DDL Auto**: `validate` on every profile — Hibernate never alters the schema; a mismatch with the entities fails startup

**Dialect**: PostgreSQL dialect (auto-detected)

**Show SQL**: Configurable per environment

---

## Migration Strategy

**Tool**: Liquibase (`spring-boot-starter-liquibase`), run in-process at application startup.

- Changelogs live in `src/main/resources/db/changelog/v1/` (`001`–`034`) and run in the order of the explicit `include:` list in `db.changelog-master.yaml`. A file missing from that list never runs; add new changelogs to the end.
- Never rename an applied changelog: Liquibase identifies a changeset by `id` + `author` + filename.
- RDF (TDB2) changes have their own startup runner and log table (`rdf_migration_log`, §12).

Reversibility, the expand/contract rule and the CI gate (`.github/scripts/check-migration-compat.sh`) are documented in [`MIGRATION_ROLLBACK_AUDIT.md`](./MIGRATION_ROLLBACK_AUDIT.md).

---

## Performance Considerations

### Lazy Loading

All relationships use `FetchType.LAZY`:
- `concepts` collection in `OntologyMetadataEntity`

**Benefit**: Prevents N+1 query problems and reduces memory usage

**Note**: Requires transaction context for accessing lazy collections

### Indexing Strategy

**Current Indexes**:
- Primary keys on all `id` columns
- Unique indexes on `slug` fields, `concept_iri` and `ontologies.graph_name`
- `concepts`: `graph_name`, `ontology_metadata_id`
- Diagram, comment, audit and outbox indexes as listed in each table section above

### Query Optimization

**Repository Methods**: Use Spring Data JPA derived queries for simple filters

---

## Security Considerations

### User Isolation

**Field**: `user_id` present in most entities

**Purpose**:
- Track resource ownership
- Enable user-specific queries
- Support authorization checks

**Implementation**: Populated from JWT token claims during entity creation

### Authorization Checks

**Service Layer**: `OntologySecurityService` provides methods:
- `canModify(ontologyId)` / `canModify(ontologyIri)` - Checks if user owns ontology or is admin
- `canModifyConcept(conceptId)` - Checks if user owns concept's ontology or is admin
- `canModifyComment(commentId)` - Checks if user owns comment or is admin
- `belongsToUserBySlug(slug)` - Ownership check used by the diagram write paths
- `canSeePendingEdits(ontologySlug)` - Visibility of staged diagram edits

**Annotations**: `@PreAuthorize` on controller methods enforces access control

### Data Privacy

**No Sensitive Data**: Database does not store passwords or authentication credentials (handled by Keycloak)

**User IDs**: Stored as strings from OAuth2 JWT `sub` claim

---

## Backup and Recovery

### Recommended Backup Strategy

#### PostgreSQL
- **Full backups**: Daily using `pg_dump`
- **Incremental backups**: WAL archiving for point-in-time recovery
- **Retention**: 30 days minimum

#### Jena Fuseki/TDB2
- **Full backups**: Daily backup of TDB2 data directory
- **Consistency**: Stop writes or use TDB2 backup utilities
- **Retention**: Synchronized with PostgreSQL backups

### Recovery Considerations

**Data Consistency**: Both PostgreSQL and Fuseki must be restored to the same point in time to maintain referential integrity through `graph_name` and IRI references.

---

## Appendix

### Entity Class Locations

| Entity | File Path |
|--------|-----------|
| `OntologyMetadataEntity` | `src/main/java/com/dia/ismdtoolbackend/entity/OntologyMetadataEntity.java` |
| `ConceptMetadataEntity` | `src/main/java/com/dia/ismdtoolbackend/entity/ConceptMetadataEntity.java` |
| `CommentEntity` | `src/main/java/com/dia/ismdtoolbackend/entity/CommentEntity.java` |
| `ValidationReportEntity` | `src/main/java/com/dia/ismdtoolbackend/entity/ValidationReportEntity.java` |
| `Diagram*Entity`, `NkdConceptSnapshotEntity` | `src/main/java/com/dia/ismdtoolbackend/entity/` |
| `OutboxEntry` | `src/main/java/com/dia/ismdtoolbackend/outbox/OutboxEntry.java` |
| `RenameEvent` | `src/main/java/com/dia/ismdtoolbackend/rename/RenameEvent.java` |
| `DeleteAuditEntry` | `src/main/java/com/dia/ismdtoolbackend/audit/DeleteAuditEntry.java` |
| `PublicationEntity`, `PublicationFileEntity` | `src/main/java/com/dia/ismdtoolbackend/publication/archive/` |
| `RdfMigrationEntity` | `src/main/java/com/dia/ismdtoolbackend/rdfmigration/RdfMigrationEntity.java` |

### Repository Class Locations

| Repository | File Path |
|------------|-----------|
| `OntologyMetadataRepository` | `src/main/java/com/dia/ismdtoolbackend/repository/OntologyMetadataRepository.java` |
| `ConceptMetadataRepository` | `src/main/java/com/dia/ismdtoolbackend/repository/ConceptMetadataRepository.java` |
| `CommentRepository` | `src/main/java/com/dia/ismdtoolbackend/repository/CommentRepository.java` |
| `ValidationReportRepository` | `src/main/java/com/dia/ismdtoolbackend/repository/ValidationReportRepository.java` |
| `Diagram*Repository`, `NkdConceptSnapshotRepository` | `src/main/java/com/dia/ismdtoolbackend/repository/` |
| `OutboxEntryRepository` | `src/main/java/com/dia/ismdtoolbackend/outbox/` |
| `RenameEventRepository` | `src/main/java/com/dia/ismdtoolbackend/rename/` |
| `DeleteAuditRepository` | `src/main/java/com/dia/ismdtoolbackend/audit/` |
| `PublicationRepository`, `PublicationFileRepository` | `src/main/java/com/dia/ismdtoolbackend/publication/archive/` |
| `RdfMigrationRepository` | `src/main/java/com/dia/ismdtoolbackend/rdfmigration/` |

### Configuration Class Locations

| Configuration | File Path |
|---------------|-----------|
| `JpaAuditingConfig` | `src/main/java/com/dia/ismdtoolbackend/config/JpaAuditingConfig.java` |
| Database Properties | `src/main/resources/application.properties` |
| Liquibase changelogs | `src/main/resources/db/changelog/` |

---

**Document Version**: 1.1
**Last Updated**: 2026-12-18
**Author**: Richard Koubek (generated)
**Project**: ISMD Tool Backend