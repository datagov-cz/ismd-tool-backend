package com.dia.ismdtoolbackend.rename;

import com.dia.ismdtoolbackend.config.security.SecurityUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class RenameEventWriterTest {

    private static final Instant NOW = Instant.parse("2026-12-03T10:15:30Z");
    private static final String GRAPH = "https://slovník.gov.cz/silnice";

    private final RenameEventRepository repository = mock(RenameEventRepository.class);
    private final RenameEventWriter writer = new RenameEventWriter(repository, Clock.fixed(NOW, ZoneOffset.UTC));

    @BeforeEach
    void signIn() {
        SecurityUser user = new SecurityUser("sub-1", "renamer", List.of("ROLE_USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @SuppressWarnings("unchecked")
    void oneRowPerChangedIri_sharingTheRenamesActorTimeAndVocabulary() {
        writer.write(RenameCause.VOCABULARY_RENAME, 7L, GRAPH, List.of(
                new RenameEventWriter.Renamed(RenamedEntityType.VOCABULARY, "https://slovník.gov.cz/doprava", GRAPH,
                        "Doprava", "Silnice"),
                new RenameEventWriter.Renamed(RenamedEntityType.CONCEPT, "https://slovník.gov.cz/doprava/pojem/auto",
                        GRAPH + "/pojem/auto", "Auto", "Auto")));

        ArgumentCaptor<Iterable<RenameEvent>> saved = ArgumentCaptor.forClass(Iterable.class);
        verify(repository).saveAll(saved.capture());
        assertThat(saved.getValue())
                .extracting(RenameEvent::getEntityType, RenameEvent::getOldIri, RenameEvent::getNewIri,
                        RenameEvent::getOldName, RenameEvent::getNewName)
                .containsExactly(
                        tuple(RenamedEntityType.VOCABULARY, "https://slovník.gov.cz/doprava", GRAPH, "Doprava", "Silnice"),
                        tuple(RenamedEntityType.CONCEPT, "https://slovník.gov.cz/doprava/pojem/auto",
                                GRAPH + "/pojem/auto", "Auto", "Auto"));
        assertThat(saved.getValue()).allSatisfy(event -> {
            assertThat(event.getRenamedAt()).isEqualTo(NOW);
            assertThat(event.getActorId()).isEqualTo("sub-1");
            assertThat(event.getCause()).isEqualTo(RenameCause.VOCABULARY_RENAME);
            assertThat(event.getOntologyId()).isEqualTo(7L);
            assertThat(event.getGraphName()).isEqualTo(GRAPH);
        });
    }

    @Test
    void nothingRenamed_writesNothing() {
        writer.write(RenameCause.CONCEPT_RENAME, 7L, GRAPH, List.of());

        verifyNoInteractions(repository);
    }
}
