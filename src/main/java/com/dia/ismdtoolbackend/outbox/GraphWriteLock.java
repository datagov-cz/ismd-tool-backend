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
 * Keeps a vocabulary edit, which reads, replaces and possibly moves the whole graph, apart from the queued
 * writes to that graph within this instance. Any number of queued writes may run together; an edit runs alone.
 * Whoever comes second is rejected, never queued. Both last until the transaction completes.
 */
@Component
public class GraphWriteLock {

    private final Map<String, Integer> writers = new HashMap<>();
    private final Set<String> edited = new HashSet<>();

    /** Enters as a writer of single concepts; rejected while the vocabulary is edited. */
    void enterUntilCompletion(String graph) {
        requireSynchronization();
        synchronized (this) {
            if (edited.contains(graph)) {
                throw busy(graph);
            }
            writers.merge(graph, 1, Integer::sum);
        }
        onCompletion(() -> writers.computeIfPresent(graph, (g, count) -> count == 1 ? null : count - 1));
    }

    /** Claims the graph for a vocabulary edit; rejected while another edit or a writer holds it. */
    public void claimUntilCompletion(String graph) {
        requireSynchronization();
        synchronized (this) {
            if (writers.containsKey(graph) || !edited.add(graph)) {
                throw busy(graph);
            }
        }
        onCompletion(() -> edited.remove(graph));
    }

    private static void requireSynchronization() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("A graph claim is bound to a transaction and needs one");
        }
    }

    /** Default order: lowest precedence, so the release runs after every ordered synchronization. */
    private void onCompletion(Runnable release) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                synchronized (GraphWriteLock.this) {
                    release.run();
                }
            }
        });
    }

    private static OntologyCreationConflictException busy(String graph) {
        return new OntologyCreationConflictException(
                "Se slovníkem právě pracuje jiná operace, zkuste to za chvíli znovu: " + graph);
    }
}
