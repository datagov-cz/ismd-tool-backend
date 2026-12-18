package com.dia.ismdtoolbackend.service.snapshot;

import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.service.NkdSnapshotService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * The per-owner unit of work for {@link NkdSnapshotWarmer}: snapshots one owner concept's published NKD
 * link-targets in one {@code REQUIRES_NEW} transaction. It writes PostgreSQL snapshot rows only; a copy never
 * reaches the graph.
 *
 * <p>Why its own bean + {@code REQUIRES_NEW}: a per-target failure (e.g. the unique-constraint race two
 * concurrent warms hit) marks the current transaction rollback-only, and catching it does not clear that
 * flag — so a shared transaction would let one poisoned target roll back the whole graph's batch at
 * commit. Isolating each owner means a failure loses only that owner; the rest commit.
 */
@Component
@RequiredArgsConstructor
public class NkdSnapshotOwnerWarmer {

    private final NkdSnapshotService nkdSnapshotService;

    /** A published NKD link-target of one owner concept. */
    public record Target(String nkdIri, String linkType) {
    }

    /**
     * Snapshots all {@code targets} for {@code owner} in its own transaction, isolated from sibling owners.
     * Reads NKD only through {@code nkd}, fetched before the transaction. An existing copy is re-evaluated,
     * never overwritten; only a first-time link materializes one.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void warmOwner(ConceptMetadataEntity owner, List<Target> targets, NkdLookup nkd) {
        for (Target t : targets) {
            nkdSnapshotService.refreshOrSeedForWarming(owner, t.nkdIri(), t.linkType(), nkd);
        }
    }
}
