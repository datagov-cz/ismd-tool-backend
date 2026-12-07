package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import com.dia.ismdtoolbackend.exception.OntologyUploadInProgressException;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VocabularyLockTest {

    private static final String VOCABULARY = "https://slovník.gov.cz/agendový/100";
    private static final String OTHER_VOCABULARY = "https://slovník.gov.cz/agendový/200";

    private final VocabularyLock lock = new VocabularyLock();

    @Test
    void aClaimedVocabularyCannotBeClaimedAgain() {
        lock.claim(VOCABULARY);

        assertThatThrownBy(() -> lock.claim(VOCABULARY)).isInstanceOf(OntologyUploadInProgressException.class);
    }

    @Test
    void differentVocabulariesAreClaimedSideBySide() {
        lock.claim(VOCABULARY);

        assertThatCode(() -> lock.claim(OTHER_VOCABULARY)).doesNotThrowAnyException();
    }

    @Test
    void aClosedClaimFreesTheVocabulary() {
        lock.claim(VOCABULARY).close();

        assertThatCode(() -> lock.claim(VOCABULARY)).doesNotThrowAnyException();
    }

    @Test
    void aTransactionClaimBlocksAnUploadUntilCompletion() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            lock.claimUntilCompletion(VOCABULARY, OTHER_VOCABULARY);
            assertThatThrownBy(() -> lock.claim(OTHER_VOCABULARY))
                    .isInstanceOf(OntologyUploadInProgressException.class);

            TransactionSynchronizationManager.getSynchronizations().forEach(
                    s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            assertThatCode(() -> lock.claim(VOCABULARY)).doesNotThrowAnyException();
            assertThatCode(() -> lock.claim(OTHER_VOCABULARY)).doesNotThrowAnyException();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void aRefusedTransactionClaimKeepsNothing() {
        lock.claim(OTHER_VOCABULARY);
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> lock.claimUntilCompletion(VOCABULARY, OTHER_VOCABULARY))
                    .isInstanceOf(OntologyCreationConflictException.class);
            assertThatCode(() -> lock.claim(VOCABULARY)).doesNotThrowAnyException();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void aTransactionClaimMayNameOneSlugTwice() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatCode(() -> lock.claimUntilCompletion(VOCABULARY, "https://jiný.example/100"))
                    .doesNotThrowAnyException();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void aTransactionClaimNeedsATransaction() {
        assertThatThrownBy(() -> lock.claimUntilCompletion(VOCABULARY)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void vocabulariesSharingASlugExcludeEachOther() {
        lock.claim(VOCABULARY);

        assertThatThrownBy(() -> lock.claim("https://jiný.example/100"))
                .isInstanceOf(OntologyUploadInProgressException.class);
    }
}
