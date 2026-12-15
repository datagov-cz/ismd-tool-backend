package com.dia.ismdtoolbackend.entity;

import com.dia.ismdtoolbackend.enums.OntologyValidationStatus;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "ontologies")
@EntityListeners(AuditingEntityListener.class)
@NoArgsConstructor
@Getter
@Setter
public class OntologyMetadataEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, name = "slug")
    private String slug;

    @Column(name = "graph_name", unique = true)
    private String graphName;

    @Column(name = "user_id")
    private String userId;

    @Column(name = "is_published")
    private Boolean isPublished;

    /** Outcome of the most recent validation; null until the ontology is first validated. */
    @Column(name = "last_validation_status")
    @Enumerated(EnumType.STRING)
    private OntologyValidationStatus lastValidationStatus;

    /** When validation status was last set. */
    @Column(name = "last_validation_at", columnDefinition = "timestamptz")
    private Instant lastValidationAt;

    @JsonIgnore
    @OneToMany(mappedBy = "ontologyMetadata", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<ConceptMetadataEntity> concepts = new ArrayList<>();

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** Edit revision of the vocabulary. Changed only by the repository's {@code incrementRevision}, never by a save. */
    @Column(name = "revision", nullable = false, insertable = false, updatable = false)
    private long revision;
}