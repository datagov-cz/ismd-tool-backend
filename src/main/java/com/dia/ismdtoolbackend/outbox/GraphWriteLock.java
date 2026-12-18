package com.dia.ismdtoolbackend.outbox;

import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Keeps a vocabulary edit or a concept delete, which read the graph to decide what they write, apart from the queued
 * writes to that graph within this instance. Any number of queued writes may run together; a claim runs alone, except
 * beside writes of its own transaction. Whoever comes second is rejected, never queued. Both last until the
 * transaction completes.
 */
@Component
public class GraphWriteLock {

    private final Map<String, Integer> writers = new HashMap<>();
    private final Set<String> edited = new HashSet<>();

    /** Enters as a writer of single concepts; rejected while another transaction claims the graph. */
    void enterUntilCompletion(String graph) {
        Share share = share();
        if (share.entered.contains(graph) || share.claimed.contains(graph)) {
            return;
        }
        synchronized (this) {
            if (edited.contains(graph)) {
                throw busy(graph);
            }
            writers.merge(graph, 1, Integer::sum);
        }
        share.entered.add(graph);
    }

    /** Claims the graph; rejected while another claim or another transaction's writer holds it. */
    public void claimUntilCompletion(String graph) {
        Share share = share();
        if (share.claimed.contains(graph)) {
            return;
        }
        synchronized (this) {
            int others = writers.getOrDefault(graph, 0) - (share.entered.contains(graph) ? 1 : 0);
            if (others > 0 || !edited.add(graph)) {
                throw busy(graph);
            }
        }
        share.claimed.add(graph);
    }

    /** This transaction's holdings; a synchronization, so a transaction suspended by another keeps its own. */
    private Share share() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("A graph claim is bound to a transaction and needs one");
        }
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            if (synchronization instanceof Share share && share.lock() == this) {
                return share;
            }
        }
        Share share = new Share();
        TransactionSynchronizationManager.registerSynchronization(share);
        return share;
    }

    /** Default order: lowest precedence, so the release runs after every ordered synchronization. */
    private final class Share implements TransactionSynchronization {

        private final Set<String> entered = new HashSet<>();
        private final Set<String> claimed = new HashSet<>();

        private GraphWriteLock lock() {
            return GraphWriteLock.this;
        }

        @Override
        public void afterCompletion(int status) {
            synchronized (GraphWriteLock.this) {
                entered.forEach(graph -> writers.computeIfPresent(graph, (g, count) -> count == 1 ? null : count - 1));
                edited.removeAll(claimed);
            }
        }
    }

    private static OntologyCreationConflictException busy(String graph) {
        return new OntologyCreationConflictException(
                "Se slovníkem právě pracuje jiná operace, zkuste to za chvíli znovu: " + graph);
    }
}
