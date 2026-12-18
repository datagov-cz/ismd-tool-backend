package com.dia.ismdtoolbackend.rename;

import com.dia.ismdtoolbackend.utility.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Records a rename's IRI changes in the caller's transaction, so the rows commit or roll back with the rename.
 * The actor is the authenticated user of the request; all rows of one rename share its time.
 */
@Component
@RequiredArgsConstructor
public class RenameEventWriter {

    /** One changed IRI; names are Czech and may be null. */
    public record Renamed(RenamedEntityType type, String oldIri, String newIri, String oldName, String newName) {
    }

    private final RenameEventRepository repository;
    private final Clock clock;

    @Transactional(propagation = Propagation.MANDATORY)
    public void write(RenameCause cause, Long ontologyId, String graphName, List<Renamed> renamed) {
        if (renamed.isEmpty()) {
            return;
        }
        String actorId = SecurityUtils.getCurrentUser().getUserId();
        Instant now = Instant.now(clock);
        repository.saveAll(renamed.stream().map(r -> {
            RenameEvent event = new RenameEvent();
            event.setRenamedAt(now);
            event.setActorId(actorId);
            event.setCause(cause);
            event.setEntityType(r.type());
            event.setOldIri(r.oldIri());
            event.setNewIri(r.newIri());
            event.setOldName(r.oldName());
            event.setNewName(r.newName());
            event.setOntologyId(ontologyId);
            event.setGraphName(graphName);
            return event;
        }).toList());
    }
}
