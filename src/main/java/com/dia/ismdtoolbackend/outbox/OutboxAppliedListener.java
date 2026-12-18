package com.dia.ismdtoolbackend.outbox;

/** Told after a relay pass has written at least one change to Fuseki, so readers can drop what they hold. */
public interface OutboxAppliedListener {

    void outboxApplied();
}
