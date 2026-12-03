package com.dia.ismdtoolbackend.service.impl;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.rename.RenameCause;
import com.dia.ismdtoolbackend.rename.RenameEventWriter;
import com.dia.ismdtoolbackend.rename.RenamedEntityType;
import com.dia.ismdtoolbackend.repository.IriReference;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RenamedIriReferencesTest {

    private static final String OLD = "https://slovník.gov.cz/doprava/pojem/auto";
    private static final String NEW = "https://slovník.gov.cz/doprava/pojem/automobil";
    private static final String OWN = "https://slovník.gov.cz/doprava";
    private static final String OTHER = "https://slovník.gov.cz/logistika";

    private final JenaTDB2Repository tdb2 = mock(JenaTDB2Repository.class);
    private final NkdSparqlClient nkd = mock(NkdSparqlClient.class);
    private final RenameEventWriter writer = mock(RenameEventWriter.class);
    private final RenamedIriReferences references = new RenamedIriReferences(tdb2, nkd, Runnable::run, writer);
    private final Logger logger = (Logger) LoggerFactory.getLogger(RenamedIriReferences.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        when(nkd.findReferencesTo(anyCollection(), anyInt())).thenReturn(Optional.of(List.of()));
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private List<String> warnings() {
        return logs.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    void oneWarningPerReferencingVocabulary_andOneForNkd() {
        when(tdb2.findReferencesFromOtherGraphs(List.of(OLD), Set.of(OWN), RenamedIriReferences.LIMIT))
                .thenReturn(List.of(new IriReference(OTHER, OTHER + "/pojem/a", OLD),
                        new IriReference(OTHER, OTHER + "/pojem/b", OLD)));
        when(nkd.findReferencesTo(List.of(OLD), RenamedIriReferences.LIMIT))
                .thenReturn(Optional.of(List.of(new IriReference(null, "https://nkd/x", OLD))));

        references.warnAfterCommit(Map.of(OLD, NEW), Set.of(OWN));

        assertThat(warnings()).containsExactly(
                "Renamed IRIs are still referenced from ISMD vocabulary " + OTHER + ": 2 reference(s), e.g. "
                        + OTHER + "/pojem/a -> " + OLD + " (now " + NEW + "); "
                        + OTHER + "/pojem/b -> " + OLD + " (now " + NEW + ")",
                "Renamed IRIs are still referenced from NKD: 1 reference(s), e.g. https://nkd/x -> " + OLD
                        + " (now " + NEW + ")");
    }

    @Test
    void noReferences_noWarning() {
        references.warnAfterCommit(Map.of(OLD, NEW), Set.of(OWN));

        assertThat(warnings()).isEmpty();
    }

    @Test
    void aFailingStoreOrASilentNkd_onlyLogs() {
        when(tdb2.findReferencesFromOtherGraphs(anyCollection(), anyCollection(), anyInt()))
                .thenThrow(new IllegalStateException("Fuseki down"));
        when(nkd.findReferencesTo(anyCollection(), anyInt())).thenReturn(Optional.empty());

        references.warnAfterCommit(Map.of(OLD, NEW), Set.of(OWN));

        assertThat(warnings()).anySatisfy(w -> assertThat(w).contains("ISMD failed", "Fuseki down"))
                .anySatisfy(w -> assertThat(w).isEqualTo("NKD did not answer the reference check of 1 renamed IRI(s)"));
    }

    @Test
    void manyIrisAreCheckedInChunks() {
        Map<String, String> moved = IntStream.range(0, 250).boxed().collect(Collectors.toMap(
                i -> OWN + "/pojem/p" + i, i -> OWN + "-nový/pojem/p" + i));

        references.warnAfterCommit(moved, Set.of(OWN));

        verify(tdb2, times(3)).findReferencesFromOtherGraphs(anyCollection(), eq(Set.of(OWN)), anyInt());
        verify(nkd, times(3)).findReferencesTo(anyCollection(), anyInt());
    }

    @Test
    void anNkdThatMissesAChunkIsNotAskedAgain() {
        Map<String, String> moved = IntStream.range(0, 250).boxed().collect(Collectors.toMap(
                i -> OWN + "/pojem/p" + i, i -> OWN + "-nový/pojem/p" + i));
        when(nkd.findReferencesTo(anyCollection(), anyInt())).thenReturn(Optional.empty());

        RenamedIriReferences.Findings found = references.find(moved.keySet(), Set.of(OWN));

        assertThat(found.nkdAnswered()).isFalse();
        verify(tdb2, times(3)).findReferencesFromOtherGraphs(anyCollection(), eq(Set.of(OWN)), anyInt());
        verify(nkd, times(1)).findReferencesTo(anyCollection(), anyInt());
    }

    @Test
    void runsOnlyOnceCommitted() {
        TransactionSynchronizationManager.initSynchronization();

        references.warnAfterCommit(Map.of(OLD, NEW), Set.of(OWN));
        verifyNoInteractions(tdb2, nkd);

        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
        synchronizations.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        verifyNoInteractions(tdb2, nkd);

        synchronizations.forEach(TransactionSynchronization::afterCommit);
        verify(nkd).findReferencesTo(List.of(OLD), RenamedIriReferences.LIMIT);
    }

    @Test
    void aFullQueue_skipsTheCheck() {
        RenamedIriReferences rejecting = new RenamedIriReferences(tdb2, nkd, task -> {
            throw new RejectedExecutionException("full");
        }, writer);

        rejecting.warnAfterCommit(Map.of(OLD, NEW), Set.of(OWN));

        assertThat(warnings()).containsExactly("Skipped the reference check of 1 renamed IRI(s): queue full");
    }

    @Test
    void nothingMoved_nothingChecked() {
        references.warnAfterCommit(Map.of(), Set.of(OWN));

        verifyNoInteractions(tdb2, nkd);
    }

    @Test
    void aRename_writesItsRowsThenChecksEveryOldIri() {
        List<RenameEventWriter.Renamed> renamed = List.of(
                new RenameEventWriter.Renamed(RenamedEntityType.CONCEPT, OLD, NEW, "Auto", "Automobil"));

        references.renamed(RenameCause.CONCEPT_RENAME, 7L, OWN, renamed, Set.of(OWN));

        verify(writer).write(RenameCause.CONCEPT_RENAME, 7L, OWN, renamed);
        verify(tdb2).findReferencesFromOtherGraphs(List.of(OLD), Set.of(OWN), RenamedIriReferences.LIMIT);
    }
}
