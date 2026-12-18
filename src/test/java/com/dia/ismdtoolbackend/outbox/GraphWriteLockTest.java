package com.dia.ismdtoolbackend.outbox;

import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GraphWriteLockTest {

    private static final String GRAPH = "https://example.org/doprava";

    private final GraphWriteLock lock = new GraphWriteLock();

    @AfterEach
    void end() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    /** One transaction on this thread: its synchronizations, which complete it. */
    private static List<TransactionSynchronization> inTransaction(Runnable work) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            work.run();
            return TransactionSynchronizationManager.getSynchronizations();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static void complete(List<TransactionSynchronization> transaction) {
        transaction.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
    }

    private void refused(Runnable work) {
        assertThatThrownBy(work::run).isInstanceOf(OntologyCreationConflictException.class);
    }

    @Test
    void writersRunTogetherAndHoldOffAClaimUntilTheLastCompletes() {
        var first = inTransaction(() -> lock.enterUntilCompletion(GRAPH));
        var second = inTransaction(() -> lock.enterUntilCompletion(GRAPH));
        inTransaction(() -> refused(() -> lock.claimUntilCompletion(GRAPH)));

        complete(first);
        inTransaction(() -> refused(() -> lock.claimUntilCompletion(GRAPH)));

        complete(second);
        inTransaction(() -> assertThatCode(() -> lock.claimUntilCompletion(GRAPH)).doesNotThrowAnyException());
    }

    @Test
    void aClaimHoldsOffOtherWritersAndClaimsUntilItCompletes() {
        var claim = inTransaction(() -> lock.claimUntilCompletion(GRAPH));
        inTransaction(() -> refused(() -> lock.enterUntilCompletion(GRAPH)));
        inTransaction(() -> refused(() -> lock.claimUntilCompletion(GRAPH)));
        inTransaction(() -> assertThatCode(() -> lock.enterUntilCompletion(GRAPH + "-2")).doesNotThrowAnyException());

        complete(claim);
        inTransaction(() -> assertThatCode(() -> lock.enterUntilCompletion(GRAPH)).doesNotThrowAnyException());
    }

    /** A diagram commit edits a class and then deletes the VZTAH in one transaction. */
    @Test
    void aTransactionMayClaimBesideItsOwnWritesAndWriteUnderItsOwnClaim() {
        var transaction = inTransaction(() -> {
            lock.enterUntilCompletion(GRAPH);
            assertThatCode(() -> lock.claimUntilCompletion(GRAPH)).doesNotThrowAnyException();
            assertThatCode(() -> lock.enterUntilCompletion(GRAPH)).doesNotThrowAnyException();
            assertThatCode(() -> lock.claimUntilCompletion(GRAPH)).doesNotThrowAnyException();
        });
        inTransaction(() -> refused(() -> lock.enterUntilCompletion(GRAPH)));

        complete(transaction);
        inTransaction(() -> assertThatCode(() -> lock.claimUntilCompletion(GRAPH)).doesNotThrowAnyException());
    }

    /** A transaction suspended for a REQUIRES_NEW one is another transaction to it. */
    @Test
    void aSuspendedTransactionsWriterHoldsOffTheClaimOfTheOneThatRunsInside() {
        TransactionSynchronizationManager.initSynchronization();
        lock.enterUntilCompletion(GRAPH);
        List<TransactionSynchronization> outer = TransactionSynchronizationManager.getSynchronizations();
        TransactionSynchronizationManager.clearSynchronization();

        inTransaction(() -> refused(() -> lock.claimUntilCompletion(GRAPH)));

        complete(outer);
        inTransaction(() -> assertThatCode(() -> lock.claimUntilCompletion(GRAPH)).doesNotThrowAnyException());
    }

    @Test
    void aRefusalReleasesNothingOfTheHolder() {
        var writer = inTransaction(() -> lock.enterUntilCompletion(GRAPH));
        var refusedClaim = inTransaction(() -> refused(() -> lock.claimUntilCompletion(GRAPH)));
        complete(refusedClaim);
        inTransaction(() -> refused(() -> lock.claimUntilCompletion(GRAPH)));

        complete(writer);
        var claim = inTransaction(() -> lock.claimUntilCompletion(GRAPH));
        var refusedWriter = inTransaction(() -> refused(() -> lock.enterUntilCompletion(GRAPH)));
        complete(refusedWriter);
        inTransaction(() -> refused(() -> lock.enterUntilCompletion(GRAPH)));
        complete(claim);
    }

    @Test
    void aClaimNeedsATransaction() {
        assertThatThrownBy(() -> lock.enterUntilCompletion(GRAPH)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> lock.claimUntilCompletion(GRAPH)).isInstanceOf(IllegalStateException.class);
    }
}
