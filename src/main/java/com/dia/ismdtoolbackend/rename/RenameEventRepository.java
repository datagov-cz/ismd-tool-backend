package com.dia.ismdtoolbackend.rename;

import org.springframework.data.repository.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

/** Insert and read only, so the table stays append-only from the application. */
public interface RenameEventRepository extends Repository<RenameEvent, Long> {

    RenameEvent save(RenameEvent event);

    List<RenameEvent> saveAll(Iterable<RenameEvent> events);

    /** Every rename away from one of these IRIs, oldest first. */
    List<RenameEvent> findByOldIriInOrderByRenamedAtAscIdAsc(Collection<String> oldIris);

    /** The rows one rename wrote for its vocabulary: a vocabulary rename writes one. */
    List<RenameEvent> findByOntologyIdAndRenamedAtAndEntityType(Long ontologyId, Instant renamedAt,
                                                                 RenamedEntityType entityType);
}
