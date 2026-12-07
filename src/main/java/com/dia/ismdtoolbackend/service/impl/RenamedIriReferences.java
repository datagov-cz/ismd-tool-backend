package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.AsyncConfig;
import com.dia.ismdtoolbackend.rename.RenameCause;
import com.dia.ismdtoolbackend.rename.RenameEventWriter;
import com.dia.ismdtoolbackend.repository.IriReference;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Collectors;

/**
 * Records a rename: a {@code rename_event} row per changed IRI in the rename's transaction, then, after the commit and
 * off the request thread, a WARN for every reference left on an old IRI from another ISMD vocabulary or from NKD.
 * References are not rewritten; a failed check only logs.
 */
@Slf4j
@Component
class RenamedIriReferences {

    static final int CHUNK = 100;
    static final int LIMIT = 500;
    private static final int EXAMPLES = 5;

    private final JenaTDB2Repository jenaTDB2Repository;
    private final NkdSparqlClient nkdSparqlClient;
    private final Executor executor;
    private final RenameEventWriter renameEventWriter;

    RenamedIriReferences(JenaTDB2Repository jenaTDB2Repository, NkdSparqlClient nkdSparqlClient,
                         @Qualifier(AsyncConfig.RENAME_REFERENCE_CHECK_EXECUTOR) Executor executor,
                         RenameEventWriter renameEventWriter) {
        this.jenaTDB2Repository = jenaTDB2Repository;
        this.nkdSparqlClient = nkdSparqlClient;
        this.executor = executor;
        this.renameEventWriter = renameEventWriter;
    }

    /**
     * @param graphName the vocabulary's graph after the rename
     * @param ownGraphs the renamed vocabulary's graphs, whose references the rename has moved
     */
    void renamed(RenameCause cause, Long ontologyId, String graphName, List<RenameEventWriter.Renamed> renamed,
                 Set<String> ownGraphs) {
        renameEventWriter.write(cause, ontologyId, graphName, renamed);
        Map<String, String> moved = new LinkedHashMap<>();
        renamed.forEach(r -> moved.put(r.oldIri(), r.newIri()));
        warnAfterCommit(moved, ownGraphs);
    }

    /**
     * @param moved     old IRI to new IRI
     * @param ownGraphs the renamed vocabulary's graphs, whose references the rename has moved
     */
    void warnAfterCommit(Map<String, String> moved, Set<String> ownGraphs) {
        if (moved.isEmpty()) {
            return;
        }
        Map<String, String> movedCopy = Map.copyOf(moved);
        Set<String> graphsCopy = Set.copyOf(ownGraphs);
        Runnable submit = () -> {
            try {
                executor.execute(() -> check(movedCopy, graphsCopy));
            } catch (RejectedExecutionException e) {
                log.warn("Skipped the reference check of {} renamed IRI(s): queue full", movedCopy.size());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit.run();
                }
            });
        } else {
            submit.run();
        }
    }

    /**
     * What names {@code oldIris} outside {@code ownGraphs}: at most {@link #LIMIT} triples per chunk of {@link #CHUNK}
     * IRIs from each store. A failing ISMD store is recorded, not thrown; a silent NKD is {@code nkdAnswered=false}.
     */
    record Findings(List<IriReference> ismd, List<IriReference> nkd, String ismdFailure, boolean nkdAnswered) {
    }

    Findings find(Collection<String> oldIris, Set<String> ownGraphs) {
        List<String> iris = List.copyOf(new LinkedHashSet<>(oldIris));
        List<IriReference> ismd = new ArrayList<>();
        List<IriReference> nkd = new ArrayList<>();
        String ismdFailure = null;
        boolean nkdAnswered = true;
        for (int from = 0; from < iris.size(); from += CHUNK) {
            List<String> chunk = iris.subList(from, Math.min(from + CHUNK, iris.size()));
            try {
                ismd.addAll(jenaTDB2Repository.findReferencesFromOtherGraphs(chunk, ownGraphs, LIMIT));
            } catch (RuntimeException e) {
                ismdFailure = e.getMessage();
                log.warn("Reference check in ISMD failed for {} renamed IRI(s): {}", chunk.size(), e.getMessage());
            }
            if (nkdAnswered) {
                // An NKD that misses one chunk is not asked again: each miss can cost the full NKD timeout.
                Optional<List<IriReference>> answer = nkdSparqlClient.findReferencesTo(chunk, LIMIT);
                answer.ifPresent(nkd::addAll);
                nkdAnswered = answer.isPresent();
            }
        }
        return new Findings(ismd, nkd, ismdFailure, nkdAnswered);
    }

    void check(Map<String, String> moved, Set<String> ownGraphs) {
        Findings found = find(moved.keySet(), ownGraphs);
        found.ismd().stream().collect(Collectors.groupingBy(IriReference::graph)).forEach((graph, references) ->
                log.warn("Renamed IRIs are still referenced from ISMD vocabulary {}: {} reference(s), e.g. {}",
                        graph, references.size(), examples(references, moved)));
        if (!found.nkd().isEmpty()) {
            log.warn("Renamed IRIs are still referenced from NKD: {} reference(s), e.g. {}", found.nkd().size(),
                    examples(found.nkd(), moved));
        }
        if (!found.nkdAnswered()) {
            log.warn("NKD did not answer the reference check of {} renamed IRI(s)", moved.size());
        }
    }

    private static String examples(List<IriReference> references, Map<String, String> moved) {
        return references.stream().limit(EXAMPLES)
                .map(r -> r.referrer() + " -> " + r.target() + " (now " + moved.get(r.target()) + ")")
                .collect(Collectors.joining("; "));
    }
}
