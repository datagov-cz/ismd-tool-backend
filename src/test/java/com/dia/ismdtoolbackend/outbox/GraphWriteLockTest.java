package com.dia.ismdtoolbackend.outbox;

import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GraphWriteLockTest {

    private static final String GRAPH = "https://example.org/doprava";

    private final GraphWriteLock lock = new GraphWriteLock();

    @BeforeEach
    void begin() {
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void end() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private void complete() {
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.initSynchronization();
    }

    @Test
    void writersRunTogetherAndHoldOffAnEditUntilTheLastCompletes() {
        lock.enterUntilCompletion(GRAPH);
        var first = TransactionSynchronizationManager.getSynchronizations().get(0);
        lock.enterUntilCompletion(GRAPH);
        assertThatThrownBy(() -> lock.claimUntilCompletion(GRAPH)).isInstanceOf(OntologyCreationConflictException.class);

        first.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        assertThatThrownBy(() -> lock.claimUntilCompletion(GRAPH)).isInstanceOf(OntologyCreationConflictException.class);

        TransactionSynchronizationManager.getSynchronizations().get(1)
                .afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        assertThatCode(() -> lock.claimUntilCompletion(GRAPH)).doesNotThrowAnyException();
    }

    @Test
    void anEditHoldsOffWritersAndOtherEditsUntilItCompletes() {
        lock.claimUntilCompletion(GRAPH);
        assertThatThrownBy(() -> lock.enterUntilCompletion(GRAPH)).isInstanceOf(OntologyCreationConflictException.class);
        assertThatThrownBy(() -> lock.claimUntilCompletion(GRAPH)).isInstanceOf(OntologyCreationConflictException.class);
        assertThatCode(() -> lock.enterUntilCompletion(GRAPH + "-2")).doesNotThrowAnyException();

        complete();
        assertThatCode(() -> lock.enterUntilCompletion(GRAPH)).doesNotThrowAnyException();
    }

    @Test
    void aRefusalReleasesNothingOfTheHolder() {
        lock.enterUntilCompletion(GRAPH);
        assertThatThrownBy(() -> lock.claimUntilCompletion(GRAPH)).isInstanceOf(OntologyCreationConflictException.class);
        complete();

        lock.claimUntilCompletion(GRAPH);
        assertThatThrownBy(() -> lock.enterUntilCompletion(GRAPH)).isInstanceOf(OntologyCreationConflictException.class);
    }

    @Test
    void aClaimNeedsATransaction() {
        TransactionSynchronizationManager.clearSynchronization();

        assertThatThrownBy(() -> lock.enterUntilCompletion(GRAPH)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> lock.claimUntilCompletion(GRAPH)).isInstanceOf(IllegalStateException.class);
    }
}
