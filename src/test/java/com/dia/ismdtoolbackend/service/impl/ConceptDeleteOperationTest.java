package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.audit.DeleteAuditWriter;
import com.dia.ismdtoolbackend.testsupport.security.SignedInAdmin;
import com.dia.ismdtoolbackend.exception.ConceptNotFoundException;
import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.outbox.GraphWriteLock;
import com.dia.ismdtoolbackend.outbox.OutboxEntryRepository;
import com.dia.ismdtoolbackend.outbox.OutboxRelayTrigger;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.dia.ismdtoolbackend.service.impl.ConceptServiceTestData.CONCEPT_ID;
import static com.dia.ismdtoolbackend.service.impl.ConceptServiceTestData.CONCEPT_IRI;
import static com.dia.ismdtoolbackend.service.impl.ConceptServiceTestData.GRAPH_NAME;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@ExtendWith(SignedInAdmin.class)
class ConceptDeleteOperationTest {

    private ConceptMetadataRepository conceptMetadataRepository;
    private JenaTDB2Repository jenaTDB2Repository;
    private OutboxWriter outboxWriter;
    private OutboxRelayTrigger outboxRelayTrigger;
    private DeleteAuditWriter deleteAuditWriter;
    private OutboxEntryRepository outboxRepository;
    private GraphWriteLock graphWriteLock;
    private ConceptDeleteOperation operation;

    private ConceptMetadataEntity concept;

    @BeforeEach
    void setUp() {
        ConceptServiceFixture fixture = new ConceptServiceFixture();
        conceptMetadataRepository = fixture.conceptMetadataRepository();
        jenaTDB2Repository = fixture.jenaTDB2Repository();
        outboxWriter = fixture.outboxWriter();
        outboxRelayTrigger = fixture.outboxRelayTrigger();
        deleteAuditWriter = fixture.deleteAuditWriter();
        outboxRepository = fixture.outboxRepository();
        graphWriteLock = fixture.graphWriteLock();
        operation = fixture.buildDeleteOperation();

        concept = ConceptServiceTestData.concept();
    }

    /** The concept exists and nothing in its graph points at it. */
    private void givenConceptWithoutRelated() {
        when(conceptMetadataRepository.findWithLockById(CONCEPT_ID)).thenReturn(Optional.of(concept));
        when(jenaTDB2Repository.findRelatedConceptUris(CONCEPT_IRI, GRAPH_NAME)).thenReturn(new ArrayList<>());
    }

    @Test
    void enqueuesTheDeleteAndRemovesTheRowWithoutRequiringRdf() {
        givenConceptWithoutRelated();
        when(conceptMetadataRepository.findByConceptIri(CONCEPT_IRI)).thenReturn(Optional.of(concept));

        operation.deleteConcept(CONCEPT_ID);

        verify(outboxWriter).enqueueDeleteConcepts(GRAPH_NAME, CONCEPT_IRI, List.of(CONCEPT_IRI));
        verify(conceptMetadataRepository).deleteAll(List.of(concept));
        verify(jenaTDB2Repository, never()).graphHasData(anyString());
        verify(jenaTDB2Repository, never()).conceptNotFoundInGraph(anyString(), anyString());
    }

    @Test
    void recordsTheDeleteWithTheRelatedConceptsThatWentWithIt() {
        String related = GRAPH_NAME + "/pojem/vlastnost";
        ConceptMetadataEntity relatedConcept = ConceptServiceTestData.concept();
        relatedConcept.setId(2L);
        relatedConcept.setConceptIri(related);
        concept.setSlug("test-concept");
        when(conceptMetadataRepository.findWithLockById(CONCEPT_ID)).thenReturn(Optional.of(concept));
        when(jenaTDB2Repository.findRelatedConceptUris(CONCEPT_IRI, GRAPH_NAME))
                .thenReturn(new ArrayList<>(List.of(related)));
        when(conceptMetadataRepository.findByConceptIri(related)).thenReturn(Optional.of(relatedConcept));
        when(conceptMetadataRepository.findByConceptIri(CONCEPT_IRI)).thenReturn(Optional.of(concept));

        operation.deleteConcept(CONCEPT_ID);

        verify(deleteAuditWriter).concept(CONCEPT_ID, CONCEPT_IRI, "test-concept", concept.getConceptName(),
                GRAPH_NAME, List.of(related));
    }

    @Test
    void enqueuesInsteadOfDeletingFromTdb2Directly() {
        givenConceptWithoutRelated();

        operation.deleteConcept(CONCEPT_ID);

        verify(outboxWriter).enqueueDeleteConcepts(eq(GRAPH_NAME), eq(CONCEPT_IRI), anyList());
        verify(conceptMetadataRepository).deleteAll(anyList());
        verify(outboxRelayTrigger).nudgeAfterCommit();
        verify(jenaTDB2Repository, never()).deleteConceptsFromGraph(anyList(), anyString());
    }

    /** The row lock serializes concurrent edits and deletes of one concept. */
    @Test
    void takesThePessimisticRowLock() {
        givenConceptWithoutRelated();

        operation.deleteConcept(CONCEPT_ID);

        verify(conceptMetadataRepository).findWithLockById(CONCEPT_ID);
        verify(conceptMetadataRepository, never()).findById(CONCEPT_ID);
    }

    @Test
    void rejectsAnUnknownConcept() {
        when(conceptMetadataRepository.findWithLockById(CONCEPT_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> operation.deleteConcept(CONCEPT_ID))
                .isInstanceOf(ConceptNotFoundException.class)
                .hasMessage("Metadata pojmu s id " + CONCEPT_ID + " nebyla nalezena.");
        verify(jenaTDB2Repository, never()).deleteConceptsFromGraph(anyList(), anyString());
        verify(conceptMetadataRepository, never()).deleteAll(any());
    }

    /** What goes with the concept is read from the graph, so the graph is held first. */
    @Test
    void claimsTheGraphBeforeReadingWhatGoesWithIt() {
        givenConceptWithoutRelated();

        operation.deleteConcept(CONCEPT_ID);

        InOrder order = inOrder(graphWriteLock, outboxRepository, jenaTDB2Repository);
        order.verify(graphWriteLock).claimUntilCompletion(GRAPH_NAME);
        order.verify(outboxRepository).existsEarlierUnappliedForGraph(GRAPH_NAME, Long.MAX_VALUE);
        order.verify(jenaTDB2Repository).findRelatedConceptUris(CONCEPT_IRI, GRAPH_NAME);
    }

    /** A queued write not yet in the graph could be a property pointing here, which the read would miss. */
    @Test
    void refusesWhileAWriteOfTheGraphIsUnapplied() {
        when(conceptMetadataRepository.findWithLockById(CONCEPT_ID)).thenReturn(Optional.of(concept));
        when(outboxRepository.existsEarlierUnappliedForGraph(GRAPH_NAME, Long.MAX_VALUE)).thenReturn(true);

        assertThatThrownBy(() -> operation.deleteConcept(CONCEPT_ID))
                .isInstanceOf(OntologyCreationConflictException.class);
        verify(jenaTDB2Repository, never()).findRelatedConceptUris(anyString(), anyString());
        verify(outboxWriter, never()).enqueueDeleteConcepts(anyString(), anyString(), anyList());
        verify(conceptMetadataRepository, never()).deleteAll(any());
    }

    /** A diagram commit edits a class, then deletes the VZTAH, in one transaction: its own row is no reason to wait. */
    @Test
    void doesNotWaitForRowsOfItsOwnTransaction() {
        givenConceptWithoutRelated();
        when(outboxWriter.enqueuedInTransaction()).thenReturn(Set.of(7L));

        operation.deleteConcept(CONCEPT_ID);

        verify(outboxRepository).existsUnappliedForGraphExcept(GRAPH_NAME, Set.of(7L));
        verify(outboxRepository, never()).existsEarlierUnappliedForGraph(anyString(), anyLong());
        verify(outboxWriter).enqueueDeleteConcepts(GRAPH_NAME, CONCEPT_IRI, List.of(CONCEPT_IRI));
    }
}
