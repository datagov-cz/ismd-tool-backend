package com.dia.ismdtoolbackend.rename;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** One IRI a rename changed. Rows are only inserted; {@link RenameEventRepository} has no update or delete. */
@Entity
@Table(name = "rename_event")
@NoArgsConstructor
@Getter
@Setter
public class RenameEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "renamed_at", nullable = false, columnDefinition = "timestamptz")
    private Instant renamedAt;

    /** Keycloak {@code sub} of the user who renamed. */
    @Column(name = "actor_id", nullable = false)
    private String actorId;

    @Column(name = "cause", nullable = false, length = 32)
    @Enumerated(EnumType.STRING)
    private RenameCause cause;

    @Column(name = "entity_type", nullable = false, length = 32)
    @Enumerated(EnumType.STRING)
    private RenamedEntityType entityType;

    @Column(name = "old_iri", nullable = false, length = 1024)
    private String oldIri;

    @Column(name = "new_iri", nullable = false, length = 1024)
    private String newIri;

    /** Czech name before the rename: the old IRI no longer resolves to it. */
    @Column(name = "old_name", length = 1024)
    private String oldName;

    @Column(name = "new_name", length = 1024)
    private String newName;

    @Column(name = "ontology_id", nullable = false)
    private Long ontologyId;

    /** The vocabulary's graph after the rename. */
    @Column(name = "graph_name", nullable = false, length = 1024)
    private String graphName;
}
