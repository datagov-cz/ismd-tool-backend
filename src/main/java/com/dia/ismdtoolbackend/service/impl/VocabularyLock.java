package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import com.dia.ismdtoolbackend.exception.OntologyUploadInProgressException;
import com.dia.ismdtoolbackend.utility.UtilityMethods;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets one operation at a time take or leave a vocabulary IRI (upload, create, rename) within this instance,
 * so its existence check sees the earlier operation's commit and no graph is written over another's. Keyed by
 * slug, the value the database keeps unique. A second claim is rejected, never queued.
 */
@Component
class VocabularyLock {

    private final Set<String> claimed = ConcurrentHashMap.newKeySet();

    /** Claims the vocabulary for an upload, until the returned claim is closed. */
    Claim claim(String graphName) {
        String slug = UtilityMethods.extractNameFromIRI(graphName);
        if (!claimed.add(slug)) {
            throw new OntologyUploadInProgressException(
                    "Se slovníkem právě pracuje jiná operace, zkuste to za chvíli znovu: " + graphName);
        }
        return () -> claimed.remove(slug);
    }

    /**
     * Claims the vocabularies until the current transaction has committed or rolled back and every other
     * synchronization has run. All or none are claimed.
     */
    void claimUntilCompletion(String... graphNames) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("A vocabulary claim bound to a transaction needs one");
        }
        Set<String> slugs = new LinkedHashSet<>();
        for (String graphName : graphNames) {
            slugs.add(UtilityMethods.extractNameFromIRI(graphName));
        }
        Set<String> taken = new HashSet<>();
        for (String slug : slugs) {
            if (!claimed.add(slug)) {
                claimed.removeAll(taken);
                throw new OntologyCreationConflictException(
                        "Se slovníkem právě pracuje jiná operace, zkuste to za chvíli znovu: " + slug);
            }
            taken.add(slug);
        }
        // Default order: lowest precedence, so it runs after every ordered synchronization.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                claimed.removeAll(taken);
            }
        });
    }

    interface Claim extends AutoCloseable {
        @Override
        void close();
    }
}
