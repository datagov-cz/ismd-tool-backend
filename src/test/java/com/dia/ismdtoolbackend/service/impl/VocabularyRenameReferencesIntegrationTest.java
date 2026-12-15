package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.outbox.OutboxRelay;
import com.dia.ismdtoolbackend.outbox.OutboxEntryRepository;
import com.dia.ismdtoolbackend.outbox.OutboxStatus;
import com.dia.ismdtoolbackend.repository.DiagramRepository;
import com.dia.ismdtoolbackend.repository.DiagramNodeRepository;
import com.dia.ismdtoolbackend.repository.DiagramEdgeRepository;
import com.dia.ismdtoolbackend.repository.DiagramPendingEditRepository;
import com.dia.ismdtoolbackend.repository.NkdConceptSnapshotRepository;
import com.dia.ismdtoolbackend.entity.DiagramNodeEntity;
import com.dia.ismdtoolbackend.entity.DiagramEdgeEntity;
import com.dia.ismdtoolbackend.entity.DiagramPendingEditEntity;
import com.dia.ismdtoolbackend.entity.NkdConceptSnapshotEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.enums.SnapshotOrigin;
import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import com.dia.ismdtoolbackend.models.diagram.DiagramPendingEdit;
import org.springframework.transaction.support.TransactionTemplate;
import org.assertj.core.api.ThrowableAssert;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.time.LocalDateTime;
import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.security.SecurityUser;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowIT;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowTestBase;
import com.dia.ismdtoolbackend.testsupport.pg.PgTestData;
import org.apache.jena.vocabulary.DCTerms;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/** What else names a vocabulary or its concepts follows its rename, and no concept write is lost beside an edit. */
@OutboxFlowIT
@Import(NkdWritePathsIntegrationTest.Beans.class)
class VocabularyRenameReferencesIntegrationTest extends OutboxFlowTestBase {

    private static final String USER = PgTestData.USER;
    private static final String NEW_GRAPH = "https://example.org/silnice";

    @MockitoBean private NkdSparqlClient nkdSparqlClient;
    @Autowired @Qualifier("nkdConceptService") private ConceptServiceImpl conceptService;
    @Autowired @Qualifier("nkdOntologyService") private OntologyServiceImpl ontologyService;
    @Autowired private ConceptMetadataRepository concepts;
    @Autowired private OntologyMetadataRepository ontologies;
    @Autowired private PgTestData data;
    @Autowired private OutboxWriter outboxWriter;
    @Autowired private OutboxRelay relay;
    @Autowired private OutboxEntryRepository outbox;
    @Autowired private DiagramRepository diagrams;
    @Autowired private DiagramNodeRepository nodes;
    @Autowired private DiagramEdgeRepository edges;
    @Autowired private DiagramPendingEditRepository stagedEdits;
    @Autowired private NkdConceptSnapshotRepository snapshots;
    @Autowired private TransactionTemplate tx;

    private Long ontologyId;
    private String graph;

    @BeforeEach
    void setUp() {
        SecurityUser user = new SecurityUser(USER, USER, List.of("ROLE_ADMIN"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
        when(nkdSparqlClient.findPublishedAmong(anyList())).thenReturn(Optional.of(Set.of()));
        OntologyCreateModel vocabulary = new OntologyCreateModel();
        vocabulary.setNamespace("https://example.org/");
        vocabulary.setNameModel(name("Doprava"));
        var created = ontologyService.createOntology(vocabulary, USER);
        ontologyId = created.getId();
        graph = created.getGraphName();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static NameModel name(String cs) {
        return Texts.name("cs", cs);
    }

    private void rename() {
        OntologyEditModel edit = new OntologyEditModel();
        edit.setNameModel(name("Silnice"));
        assertThat(ontologyService.editOntology(ontologyId, edit).getGraphName()).isEqualTo(NEW_GRAPH);
    }

    private Long createClass(String cs, String identifier) {
        ClassConceptModel model = new ClassConceptModel();
        model.setConceptType("třída");
        model.setType("objekt");
        model.setOntologyGraphName(graph);
        model.setNamespace(graph);
        model.setIsPublic(true);
        model.setNameModel(name(cs));
        model.setIdentifier(identifier);
        return conceptService.createConcept(model, USER).getId();
    }

    private String classIri(String cs) {
        return concepts.findById(createClass(cs, null)).orElseThrow().getConceptIri();
    }

    private void describe(Long conceptId) {
        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setDescriptionModel(Texts.description("cs", "Popis pojmu"));
        conceptService.editConcept(conceptId, edit);
    }

    private boolean isDescribed(String inGraph, String iri) {
        return tdb2.fetchGraph(inGraph).getResource(iri).hasProperty(DCTerms.description);
    }

    private void describeVocabulary() {
        OntologyEditModel edit = new OntologyEditModel();
        edit.setDescriptionModel(Texts.description("cs", "Popis slovníku"));
        ontologyService.editOntology(ontologyId, edit);
    }

    private OntologyMetadataEntity vocabulary() {
        return ontologies.findById(ontologyId).orElseThrow();
    }

    private static Throwable inAnotherThread(ThrowableAssert.ThrowingCallable action) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return CompletableFuture.supplyAsync(() -> {
            SecurityContextHolder.getContext().setAuthentication(authentication);
            try {
                return catchThrowable(action);
            } finally {
                SecurityContextHolder.clearContext();
            }
        }).orTimeout(10, TimeUnit.SECONDS).join();
    }

    // --- queued concept writes ---------------------------------------------------

    @Test
    void aQueuedConceptEditHoldsOffTheVocabularyEditUntilItIsApplied() {
        Long id = createClass("Auto", null);
        tdb2.failApplyForGraph(graph);
        describe(id);

        assertThatThrownBy(this::rename).isInstanceOf(OntologyCreationConflictException.class);
        assertThatThrownBy(this::describeVocabulary).isInstanceOf(OntologyCreationConflictException.class);

        tdb2.failApplyForGraph(null);
        relay.drainOnce();
        rename();
        assertThat(isDescribed(NEW_GRAPH, NEW_GRAPH + "/pojem/auto")).isTrue();
        assertThat(tdb2.fetchGraph(graph).isEmpty()).isTrue();
    }

    /** The edit has read the whole graph and is about to replace it. */
    @Test
    void aConceptWriteDuringAVocabularyEditIsRefused() {
        Long id = createClass("Auto", null);
        AtomicReference<Throwable> during = new AtomicReference<>();
        tdb2.beforeWrite(() -> during.set(inAnotherThread(() -> describe(id))));

        describeVocabulary();

        assertThat(during.get()).isInstanceOf(OntologyCreationConflictException.class);
        describe(id);
        assertThat(isDescribed(graph, graph + "/pojem/auto")).isTrue();
        assertThat(isDescribed(graph, graph)).isTrue();
    }

    @Test
    void aVocabularyEditDuringAConceptWriteIsRefused() {
        String iri = classIri("Auto");

        tx.executeWithoutResult(status -> {
            outboxWriter.enqueueUpsert(graph, iri, Set.of(), Set.of());
            assertThat(inAnotherThread(this::rename)).isInstanceOf(OntologyCreationConflictException.class);
        });

        relay.drainOnce();
        rename();
    }

    /** It read the old graph name before the rename committed. */
    @Test
    void aConceptWritePreparedBeforeTheRenameIsRefusedAfterIt() {
        String iri = classIri("Auto");

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            assertThat(vocabulary().getGraphName()).isEqualTo(graph);
            assertThat(inAnotherThread(this::rename)).isNull();
            outboxWriter.enqueueUpsert(graph, iri, Set.of(), Set.of());
        })).isInstanceOf(OntologyCreationConflictException.class);

        assertThat(outbox.findAll()).allMatch(row -> row.getStatus() == OutboxStatus.DONE);
    }

    /** It would be applied to the moved graph. */
    @Test
    void aQueuedDeleteOfAnEarlierVocabularyWithTheNewIriHoldsOffTheRename() {
        OntologyCreateModel earlier = new OntologyCreateModel();
        earlier.setNamespace("https://example.org/");
        earlier.setNameModel(name("Silnice"));
        Long earlierId = ontologyService.createOntology(earlier, USER).getId();
        tdb2.failApplyForGraph(NEW_GRAPH);
        ontologyService.deleteOntology(earlierId);

        assertThatThrownBy(this::rename).isInstanceOf(OntologyCreationConflictException.class);

        tdb2.failApplyForGraph(null);
        relay.drainOnce();
        rename();
        relay.drainOnce();
        assertThat(tdb2.fetchGraph(NEW_GRAPH).isEmpty()).isFalse();
    }

    // --- working copies and local copies -----------------------------------------

    @Test
    void aWorkingCopyBecomesADraft() {
        Long id = createClass("Auto", null);
        ConceptMetadataEntity row = concepts.findById(id).orElseThrow();
        row.setIsPublished(true);
        concepts.saveAndFlush(row);
        OntologyMetadataEntity vocabulary = vocabulary();
        vocabulary.setIsPublished(true);
        ontologies.saveAndFlush(vocabulary);

        describeVocabulary();
        assertThat(concepts.findById(id).orElseThrow().getIsPublished()).isTrue();
        assertThat(vocabulary().getIsPublished()).isTrue();

        rename();
        assertThat(concepts.findById(id).orElseThrow().getIsPublished()).isFalse();
        assertThat(vocabulary().getIsPublished()).isFalse();
    }

    @Test
    void aLocalCopyFollowsItsOwnersGraph() {
        NkdConceptSnapshotEntity snapshot = new NkdConceptSnapshotEntity();
        snapshot.setOwningConcept(concepts.findById(createClass("Auto", null)).orElseThrow());
        snapshot.setNkdIri("https://slovník.gov.cz/cizí/pojem/x");
        snapshot.setGraphName(graph);
        snapshot.setOrigin(SnapshotOrigin.values()[0]);
        Long id = snapshots.saveAndFlush(snapshot).getId();

        rename();

        assertThat(snapshots.findById(id).orElseThrow().getGraphName()).isEqualTo(NEW_GRAPH);
    }

    // --- diagrams ----------------------------------------------------------------

    private Long node(Long diagramId, String iri, String... properties) {
        DiagramNodeEntity node = new DiagramNodeEntity();
        node.setDiagram(diagrams.findById(diagramId).orElseThrow());
        node.setConceptIri(iri);
        node.setVisibleProperties(List.of(properties));
        node.setPosX(1.0);
        node.setPosY(2.0);
        return nodes.saveAndFlush(node).getId();
    }

    private Long edge(Long diagramId, String key, String source, String target) {
        DiagramEdgeEntity edge = new DiagramEdgeEntity();
        edge.setDiagram(diagrams.findById(diagramId).orElseThrow());
        edge.setEdgeKey(key);
        edge.setLastKnownSource(source);
        edge.setLastKnownTarget(target);
        return edges.saveAndFlush(edge).getId();
    }

    /** A node outside the namespace is found and rewritten through its hidden list alone. */
    @Test
    void hiddenPropertiesFollow_evenWhenNothingElseOnTheNodeMatches() {
        String kolo = classIri("Kolo");
        String foreign = "https://example.org/doprava-2/pojem/auto";
        OntologyMetadataEntity other = data.createOntology("doprava-2", "https://example.org/doprava-2");
        Long hiding = node(data.createDiagram(other, "Cizí"), foreign);
        DiagramNodeEntity hidingNode = nodes.findById(hiding).orElseThrow();
        hidingNode.setHiddenProperties(List.of(kolo));
        nodes.saveAndFlush(hidingNode);

        rename();

        assertThat(nodes.findById(hiding).orElseThrow().getHiddenProperties())
                .containsExactly(NEW_GRAPH + "/pojem/kolo");
    }

    @Test
    void nodesAndEdgesFollow_onOtherVocabulariesDiagramsToo() {
        String auto = classIri("Auto");
        String kolo = classIri("Kolo");
        String foreign = "https://example.org/doprava-2/pojem/auto";
        OntologyMetadataEntity other = data.createOntology("doprava-2", "https://example.org/doprava-2");
        Long own = data.createDiagram(vocabulary(), "Vlastní");
        Long others = data.createDiagram(other, "Cizí");
        Long untouched = data.createDiagram(other, "Nedotčený");
        Long ownNode = node(own, auto, kolo, foreign);
        Long othersNode = node(others, auto);
        Long foreignNode = node(untouched, foreign);
        Long hierarchy = edge(own, "edge|SUBCLASS|" + auto + "|" + foreign, null, null);
        Long relationship = edge(own, kolo, auto, foreign);
        Map<Long, Long> versions = Map.of(own, data.diagramVersion(own), others, data.diagramVersion(others),
                untouched, data.diagramVersion(untouched));

        rename();

        String newAuto = NEW_GRAPH + "/pojem/auto";
        String newKolo = NEW_GRAPH + "/pojem/kolo";
        assertThat(nodes.findById(ownNode).orElseThrow().getConceptIri()).isEqualTo(newAuto);
        assertThat(nodes.findById(ownNode).orElseThrow().getVisibleProperties()).containsExactly(newKolo, foreign);
        assertThat(nodes.findById(othersNode).orElseThrow().getConceptIri()).isEqualTo(newAuto);
        assertThat(nodes.findById(foreignNode).orElseThrow().getConceptIri()).isEqualTo(foreign);
        assertThat(edges.findById(hierarchy).orElseThrow().getEdgeKey())
                .isEqualTo("edge|SUBCLASS|" + newAuto + "|" + foreign);
        DiagramEdgeEntity moved = edges.findById(relationship).orElseThrow();
        assertThat(moved.getEdgeKey()).isEqualTo(newKolo);
        assertThat(moved.getLastKnownSource()).isEqualTo(newAuto);
        assertThat(moved.getLastKnownTarget()).isEqualTo(foreign);
        // A canvas opened before the rename must not save the old IRIs back.
        assertThat(data.diagramVersion(own)).isGreaterThan(versions.get(own));
        assertThat(data.diagramVersion(others)).isGreaterThan(versions.get(others));
        assertThat(data.diagramVersion(untouched)).isEqualTo(versions.get(untouched));
    }

    private static DiagramPendingEdit overlay(LocalDateTime base) {
        DiagramPendingEdit edit = new DiagramPendingEdit();
        edit.setBaseUpdatedAt(base);
        return edit;
    }

    @Test
    void stagedEditsFollow_andACurrentOneStaysCurrent() {
        Long autoId = createClass("Auto", null);
        ConceptMetadataEntity auto = concepts.findById(autoId).orElseThrow();
        Long koloId = createClass("Kolo", null);
        ConceptMetadataEntity kolo = concepts.findById(koloId).orElseThrow();
        Long diagram = data.createDiagram(vocabulary(), "Diagram");
        DiagramPendingEdit current = overlay(auto.getUpdatedAt());
        current.setBroaderConcept(List.of(kolo.getConceptIri(), "https://example.org/jiný/pojem/x"));
        current.setExactMatch(List.of(kolo.getConceptIri()));
        data.stagePendingEdit(diagram, vocabulary(), auto.getConceptIri(), current);
        LocalDateTime longAgo = kolo.getUpdatedAt().minusDays(1);
        DiagramPendingEdit stale = overlay(longAgo);
        stale.setDomain(auto.getConceptIri());
        stale.setRange(kolo.getConceptIri());
        DiagramPendingEdit.ConvertToHierarchy convert = new DiagramPendingEdit.ConvertToHierarchy();
        convert.setAddBroaderOn(auto.getConceptIri());
        convert.setBroader(kolo.getConceptIri());
        stale.setConvertToHierarchy(convert);
        data.stagePendingEdit(diagram, vocabulary(), kolo.getConceptIri(), stale);
        Long version = data.diagramVersion(diagram);

        rename();

        String newAuto = NEW_GRAPH + "/pojem/auto";
        String newKolo = NEW_GRAPH + "/pojem/kolo";
        assertThat(data.diagramVersion(diagram)).isGreaterThan(version);
        DiagramPendingEditEntity autoRow = stagedEdits.findByDiagramIdAndConceptIri(diagram, newAuto).orElseThrow();
        assertThat(autoRow.getPendingEdit().getBroaderConcept())
                .containsExactly(newKolo, "https://example.org/jiný/pojem/x");
        assertThat(autoRow.getPendingEdit().getExactMatch()).containsExactly(newKolo);
        assertThat(autoRow.getPendingEdit().getBaseUpdatedAt())
                .isEqualTo(concepts.findById(autoId).orElseThrow().getUpdatedAt())
                .isEqualTo(autoRow.getBaseUpdatedAt());
        DiagramPendingEdit koloEdit = stagedEdits.findByDiagramIdAndConceptIri(diagram, newKolo).orElseThrow()
                .getPendingEdit();
        assertThat(koloEdit.getDomain()).isEqualTo(newAuto);
        assertThat(koloEdit.getRange()).isEqualTo(newKolo);
        assertThat(koloEdit.getConvertToHierarchy().getAddBroaderOn()).isEqualTo(newAuto);
        assertThat(koloEdit.getConvertToHierarchy().getBroader()).isEqualTo(newKolo);
        assertThat(koloEdit.getBaseUpdatedAt()).isEqualTo(longAgo);
    }

    // --- rename of one concept ---------------------------------------------------

    private void renameConcept(Long id, String cs) {
        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setNameModel(name(cs));
        conceptService.editConcept(id, edit);
    }

    @Test
    void aRenamedConceptKeepsItsPlaceOnEveryDiagram() {
        Long autoId = createClass("Auto", null);
        String auto = concepts.findById(autoId).orElseThrow().getConceptIri();
        String autobus = classIri("Autobus");
        Long diagram = data.createDiagram(vocabulary(), "Diagram");
        Long others = data.createDiagram(data.createOntology("jiny", "https://example.org/jiny"), "Cizí");
        Long node = node(diagram, auto);
        Long longerName = node(diagram, autobus, auto);
        Long othersNode = node(others, auto);
        Long edge = edge(diagram, "edge|SUBCLASS|" + autobus + "|" + auto, null, null);
        LocalDateTime base = concepts.findById(autoId).orElseThrow().getUpdatedAt();
        data.stagePendingEdit(diagram, vocabulary(), auto, overlay(base));
        Long version = data.diagramVersion(diagram);

        renameConcept(autoId, "Vozidlo");

        String vozidlo = graph + "/pojem/vozidlo";
        assertThat(nodes.findById(node).orElseThrow().getConceptIri()).isEqualTo(vozidlo);
        assertThat(nodes.findById(othersNode).orElseThrow().getConceptIri()).isEqualTo(vozidlo);
        assertThat(nodes.findById(longerName).orElseThrow().getConceptIri()).isEqualTo(autobus);
        assertThat(nodes.findById(longerName).orElseThrow().getVisibleProperties()).containsExactly(vozidlo);
        assertThat(edges.findById(edge).orElseThrow().getEdgeKey())
                .isEqualTo("edge|SUBCLASS|" + autobus + "|" + vozidlo);
        assertThat(data.diagramVersion(diagram)).isGreaterThan(version);
        // The concept itself was edited, so the edit staged before that stays out of date.
        assertThat(stagedEdits.findByDiagramIdAndConceptIri(diagram, vozidlo).orElseThrow().getPendingEdit()
                .getBaseUpdatedAt()).isEqualTo(base);
    }

    @Test
    void anEditWithoutARenameLeavesDiagramsAlone() {
        Long autoId = createClass("Auto", null);
        Long diagram = data.createDiagram(vocabulary(), "Diagram");
        node(diagram, graph + "/pojem/auto");
        Long version = data.diagramVersion(diagram);

        describe(autoId);

        assertThat(data.diagramVersion(diagram)).isEqualTo(version);
    }

    /** Rows of a concept that once had the new IRI, left on the canvas. */
    @Test
    void staleRowsUnderTheNewIriGiveWay() {
        Long autoId = createClass("Auto", null);
        String auto = graph + "/pojem/auto";
        String vozidlo = graph + "/pojem/vozidlo";
        Long diagram = data.createDiagram(vocabulary(), "Diagram");
        Long stale = node(diagram, vozidlo);
        Long live = node(diagram, auto);
        Long staleEdge = edge(diagram, vozidlo, null, null);
        Long liveEdge = edge(diagram, auto, null, null);
        data.stagePendingEdit(diagram, vocabulary(), vozidlo, overlay(null));
        DiagramPendingEdit kept = overlay(null);
        kept.setDomain("https://example.org/x");
        data.stagePendingEdit(diagram, vocabulary(), auto, kept);

        renameConcept(autoId, "Vozidlo");

        assertThat(nodes.findById(stale)).isEmpty();
        assertThat(nodes.findById(live).orElseThrow().getConceptIri()).isEqualTo(vozidlo);
        assertThat(edges.findById(staleEdge)).isEmpty();
        assertThat(edges.findById(liveEdge).orElseThrow().getEdgeKey()).isEqualTo(vozidlo);
        assertThat(stagedEdits.findByDiagramIdAndConceptIri(diagram, vozidlo).orElseThrow().getPendingEdit()
                .getDomain()).isEqualTo("https://example.org/x");
    }

    @Test
    void staleRowsUnderTheNewVocabularyIriGiveWayToo() {
        String auto = classIri("Auto");
        Long diagram = data.createDiagram(vocabulary(), "Diagram");
        Long stale = node(diagram, NEW_GRAPH + "/pojem/auto");
        Long bystander = node(diagram, NEW_GRAPH + "/pojem/jiný");
        Long live = node(diagram, auto);

        rename();

        assertThat(nodes.findById(stale)).isEmpty();
        assertThat(nodes.findById(bystander)).isPresent();
        assertThat(nodes.findById(live).orElseThrow().getConceptIri()).isEqualTo(NEW_GRAPH + "/pojem/auto");
    }
}
