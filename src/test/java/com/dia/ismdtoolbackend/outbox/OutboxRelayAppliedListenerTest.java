package com.dia.ismdtoolbackend.outbox;

import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxEntries;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A relay pass tells its listeners when, and only when, it wrote something to Fuseki. */
@ExtendWith(MockitoExtension.class)
class OutboxRelayAppliedListenerTest {

    private static final String GRAPH = "https://slovník.gov.cz/test-slovnik";

    @Mock
    private OutboxEntryRepository repository;
    @Mock
    private JenaTDB2Repository jenaTDB2Repository;
    @Mock
    private OutboxConfig config;
    @Mock
    private OutboxAppliedListener listener;
    @Mock
    private OutboxAppliedListener failingListener;

    private OutboxRelay relay;

    @BeforeEach
    void setUp() {
        relay = new OutboxRelay(repository, jenaTDB2Repository, config, List.of(failingListener, listener));
        lenient().when(config.getBatchSize()).thenReturn(10);
        lenient().doThrow(new IllegalStateException("boom")).when(failingListener).outboxApplied();
    }

    private void batch(OutboxEntry... rows) {
        when(repository.claimPendingBatch(anyInt())).thenReturn(List.of(rows));
    }

    @Test
    void anAppliedRow_notifiesEveryListener_evenAfterOneFails() {
        batch(OutboxEntries.pending(GRAPH, GRAPH, OutboxOperation.DELETE_GRAPH, 1));

        assertThat(relay.drainOnce()).isEqualTo(1);

        verify(failingListener).outboxApplied();
        verify(listener).outboxApplied();
    }

    @Test
    void anEmptyPass_notifiesNobody() {
        batch();

        relay.drainOnce();

        verify(listener, never()).outboxApplied();
    }

    @Test
    void aPassThatAppliedNothing_notifiesNobody() {
        batch(OutboxEntries.pending(GRAPH, GRAPH, OutboxOperation.DELETE_GRAPH, 1));
        doThrow(new IllegalArgumentException("bad payload")).when(jenaTDB2Repository).deleteGraph(GRAPH);

        assertThat(relay.drainOnce()).isZero();

        verify(listener, never()).outboxApplied();
    }
}
