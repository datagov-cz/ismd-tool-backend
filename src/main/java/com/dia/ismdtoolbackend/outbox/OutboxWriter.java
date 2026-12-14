package com.dia.ismdtoolbackend.outbox;

import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.Model;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Enqueues a TDB2 mutation as an {@link OutboxEntry} row. This is the write half of the
 * transactional outbox: it is called from inside a business {@code @Transactional} method, so the
 * outbox row and the Postgres metadata change commit atomically — either both land or neither does.
 *
 * <p><b>Invariant — this class is deliberately NOT {@code @Transactional} and must never become so.</b>
 * It persists via {@link OutboxEntryRepository#save} into the caller's transaction. Annotating it
 * (or calling it outside a transaction) would break the atomicity guarantee the whole pattern rests
 * on — the row could commit independently of the metadata change. The caller owns the transaction.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class OutboxWriter {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final OutboxEntryRepository repository;
    private final GraphWriteLock graphWriteLock;

    /**
     * Enqueues a concept upsert: remove {@code statementsToRemove}, add {@code statementsToAdd}.
     * Covers create (empty remove set) and edit/rename (the editor's exact change sets). The
     * triples are serialized to N-Triples so the relay applies precisely these and nothing else —
     * NOT a whole-graph replace.
     */
    public OutboxEntry enqueueUpsert(String graphName, String aggregateIri,
                                     Set<Statement> statementsToRemove, Set<Statement> statementsToAdd) {
        enterGraph(graphName);
        OutboxEntry entry = newEntry(graphName, aggregateIri, OutboxOperation.UPSERT_CONCEPT);
        entry.setDeleteTriples(OutboxTriples.toNTriples(statementsToRemove));
        entry.setInsertTriples(OutboxTriples.toNTriples(statementsToAdd));
        return persist(entry);
    }

    /** Serialize before the caller closes its model; persist in the metadata transaction. */
    public OutboxEntry enqueueCreateGraph(String graphName, Model model) {
        OutboxEntry entry = newEntry(graphName, graphName, OutboxOperation.CREATE_GRAPH);
        entry.setInsertTriples(OutboxTriples.toNTriples(model.listStatements().toList()));
        return persist(entry);
    }

    /**
     * Enqueues deletion of a set of concept IRIs (and their related triples) from a graph.
     */
    public void enqueueDeleteConcepts(String graphName, String aggregateIri, List<String> conceptIris) {
        enterGraph(graphName);
        OutboxEntry entry = newEntry(graphName, aggregateIri, OutboxOperation.DELETE_CONCEPTS);
        entry.setTargetIris(writeIriListJson(conceptIris));
        persist(entry);
    }

    /**
     * Enqueues deletion of an entire named graph (aggregate = the graph itself; no payload).
     */
    public void enqueueDeleteGraph(String graphName) {
        enterGraph(graphName);
        persist(newEntry(graphName, graphName, OutboxOperation.DELETE_GRAPH));
    }

    /**
     * Keeps a vocabulary edit from running beside this write, and refuses a write prepared against a graph the
     * vocabulary has left by a rename committed meanwhile: it would bring the old graph back and be lost.
     */
    private void enterGraph(String graphName) {
        requireTransaction();
        graphWriteLock.enterUntilCompletion(graphName);
        if (!repository.vocabularyExists(graphName)) {
            throw new OntologyCreationConflictException(
                    "Slovník byl mezitím přejmenován nebo smazán, načtěte jej znovu: " + graphName);
        }
    }

    private OutboxEntry newEntry(String graphName, String aggregateIri, OutboxOperation operation) {
        OutboxEntry entry = new OutboxEntry();
        entry.setGraphName(graphName);
        entry.setAggregateIri(aggregateIri);
        entry.setOperation(operation);
        entry.setStatus(OutboxStatus.PENDING);
        entry.setCreatedAt(Instant.now());
        entry.setSeq(repository.nextSeq());
        return entry;
    }

    private OutboxEntry persist(OutboxEntry entry) {
        requireTransaction();
        OutboxEntry saved = repository.save(entry);
        ownRows().ids.add(saved.getId());
        log.debug("Outbox enqueued: op={} aggregate={} graph={} seq={}",
                saved.getOperation(), saved.getAggregateIri(), saved.getGraphName(), saved.getSeq());
        return saved;
    }

    /** The ids of the rows this transaction has enqueued. */
    public Set<Long> enqueuedInTransaction() {
        requireTransaction();
        return Set.copyOf(ownRows().ids);
    }

    /** Kept as a synchronization, so a transaction suspended by another keeps its own. */
    private OwnRows ownRows() {
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            if (synchronization instanceof OwnRows rows) {
                return rows;
            }
        }
        OwnRows rows = new OwnRows();
        TransactionSynchronizationManager.registerSynchronization(rows);
        return rows;
    }

    private static final class OwnRows implements TransactionSynchronization {
        private final Set<Long> ids = new HashSet<>();
    }

    private static void requireTransaction() {
        // Enforce the atomicity invariant: this MUST run inside the caller's transaction so the row
        // commits with the metadata change. With no active tx, repository.save() would auto-commit
        // the row independently — a silent atomicity hole. Fail loudly instead.
        Assert.state(TransactionSynchronizationManager.isActualTransactionActive(),
                "OutboxWriter must be called within an active transaction (the caller's business "
                        + "tx) so the outbox row commits atomically with the metadata change.");
    }

    private String writeIriListJson(List<String> conceptIris) {
        try {
            return OBJECT_MAPPER.writeValueAsString(conceptIris == null ? List.of() : conceptIris);
        } catch (JacksonException e) {
            // A plain list of IRI strings cannot realistically fail to serialize; treat as a bug.
            throw new IllegalStateException("Failed to serialize concept IRI list for outbox", e);
        }
    }
}
