package com.dia.ismdtoolbackend.service.impl;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.security.SecurityUser;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.rename.RenameCause;
import com.dia.ismdtoolbackend.rename.RenameEvent;
import com.dia.ismdtoolbackend.rename.RenameEventRepository;
import com.dia.ismdtoolbackend.rename.RenamedEntityType;
import com.dia.ismdtoolbackend.rename.RenamedReferenceStatus;
import com.dia.ismdtoolbackend.rename.RenamedReferencesReader;
import com.dia.ismdtoolbackend.rename.dto.RenameImpactDto;
import com.dia.ismdtoolbackend.repository.IriReference;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.testsupport.fixtures.Texts;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowIT;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowTestBase;
import com.dia.ismdtoolbackend.testsupport.pg.PgTestData;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.vocabulary.RDFS;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A rename leaves references from other vocabularies and from NKD on the old IRI, and logs a WARN for them. */
@OutboxFlowIT
@Import(NkdWritePathsIntegrationTest.Beans.class)
class RenameReferenceWarningIntegrationTest extends OutboxFlowTestBase {

    private static final String USER = PgTestData.USER;

    @MockitoBean private NkdSparqlClient nkdSparqlClient;
    @Autowired @Qualifier("nkdConceptService") private ConceptServiceImpl conceptService;
    @Autowired @Qualifier("nkdOntologyService") private OntologyServiceImpl ontologyService;
    @Autowired private ConceptMetadataRepository concepts;
    @Autowired private RenameEventRepository renameEvents;
    @Autowired private OntologyMetadataRepository ontologies;
    @Autowired private RenamedIriReferences renamedIriReferences;

    private final Logger logger = (Logger) LoggerFactory.getLogger(RenamedIriReferences.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Long doprava;
    private String dopravaGraph;
    private String logistikaGraph;
    private String logistikaSlug;
    private RenameImpactService impact;
    private RenamedReferencesReader renamedReferences;

    @BeforeEach
    void setUp() {
        SecurityUser user = new SecurityUser(USER, USER, List.of("ROLE_ADMIN"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
        when(nkdSparqlClient.findPublishedAmong(anyList())).thenReturn(Optional.of(Set.of()));
        when(nkdSparqlClient.findReferencesTo(anyCollection(), anyInt())).thenReturn(Optional.of(List.of()));
        var created = createVocabulary("Doprava");
        doprava = created.getId();
        dopravaGraph = created.getGraphName();
        var logistika = createVocabulary("Logistika");
        logistikaGraph = logistika.getGraphName();
        logistikaSlug = logistika.getSlug();
        impact = new RenameImpactService(concepts, ontologies, tdb2, renamedIriReferences);
        renamedReferences = new RenamedReferencesReader(ontologies, concepts, renameEvents, tdb2);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        SecurityContextHolder.clearContext();
    }

    private com.dia.ismdtoolbackend.controller.dto.OntologySummaryDto createVocabulary(String cs) {
        OntologyCreateModel vocabulary = new OntologyCreateModel();
        vocabulary.setNamespace("https://example.org/");
        vocabulary.setNameModel(name(cs));
        return ontologyService.createOntology(vocabulary, USER);
    }

    private static NameModel name(String cs) {
        return Texts.name("cs", cs);
    }

    private Long createClass(String cs) {
        ClassConceptModel model = new ClassConceptModel();
        model.setConceptType("třída");
        model.setType("objekt");
        model.setOntologyGraphName(dopravaGraph);
        model.setNamespace(dopravaGraph);
        model.setIsPublic(true);
        model.setNameModel(name(cs));
        return conceptService.createConcept(model, USER).getId();
    }

    private String iriOf(Long conceptId) {
        return concepts.findById(conceptId).orElseThrow().getConceptIri();
    }

    /** {@code referrer} in the Logistika vocabulary names {@code target}. */
    private void referFromLogistika(String referrer, String target) {
        Model model = tdb2.fetchGraph(logistikaGraph);
        model.createResource(referrer).addProperty(RDFS.seeAlso, model.createResource(target));
        tdb2.saveOntologyModel(logistikaGraph, model);
    }

    private void renameConcept(Long id, String cs) {
        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setNameModel(name(cs));
        conceptService.editConcept(id, edit);
    }

    /** The async rename check appends while the test reads; doAppend holds the appender's lock. */
    private List<ILoggingEvent> loggedEvents() {
        synchronized (logs) {
            return List.copyOf(logs.list);
        }
    }

    private List<String> awaitWarnings(Predicate<List<String>> done) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        List<String> warnings = List.of();
        while (System.currentTimeMillis() < deadline) {
            warnings = loggedEvents().stream().filter(e -> e.getLevel() == Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage).toList();
            if (done.test(warnings)) {
                return warnings;
            }
            Thread.sleep(50);
        }
        return warnings;
    }

    @Test
    void aConceptRename_leavesAnotherVocabularysReferenceOnTheOldIri_andWarns() throws Exception {
        Long autoId = createClass("Auto");
        String oldIri = iriOf(autoId);
        String referrer = logistikaGraph + "/pojem/náklad";
        referFromLogistika(referrer, oldIri);

        renameConcept(autoId, "Automobil");

        String newIri = iriOf(autoId);
        assertThat(newIri).isEqualTo(dopravaGraph + "/pojem/automobil");
        assertThat(tdb2.fetchGraph(logistikaGraph).getResource(referrer).getPropertyResourceValue(RDFS.seeAlso)
                .getURI()).as("another vocabulary is not rewritten").isEqualTo(oldIri);
        assertThat(awaitWarnings(w -> !w.isEmpty())).singleElement().asString()
                .contains(logistikaGraph, referrer + " -> " + oldIri + " (now " + newIri + ")")
                .doesNotContain(dopravaGraph + " ");
        assertThat(renameEvents.findByOldIriInOrderByRenamedAtAscIdAsc(List.of(oldIri))).singleElement()
                .satisfies(event -> {
                    assertThat(event.getCause()).isEqualTo(RenameCause.CONCEPT_RENAME);
                    assertThat(event.getEntityType()).isEqualTo(RenamedEntityType.CONCEPT);
                    assertThat(event.getNewIri()).isEqualTo(newIri);
                    assertThat(event.getOldName()).isEqualTo("Auto");
                    assertThat(event.getNewName()).isEqualTo("Automobil");
                    assertThat(event.getOntologyId()).isEqualTo(doprava);
                    assertThat(event.getGraphName()).isEqualTo(dopravaGraph);
                    assertThat(event.getActorId()).isEqualTo(USER);
                });
    }

    @Test
    void aVocabularyRename_warnsForReferencesToItAndToItsConcepts_inIsmdAndInNkd() throws Exception {
        String auto = iriOf(createClass("Auto"));
        referFromLogistika(logistikaGraph + "/pojem/náklad", auto);
        referFromLogistika(logistikaGraph, dopravaGraph);
        when(nkdSparqlClient.findReferencesTo(anyCollection(), anyInt())).thenAnswer(call -> {
            Collection<String> iris = call.getArgument(0);
            return Optional.of(iris.contains(auto)
                    ? List.of(new IriReference(null, "https://slovník.gov.cz/jiný/pojem/x", auto))
                    : List.of());
        });

        OntologyEditModel edit = new OntologyEditModel();
        edit.setNameModel(name("Silnice"));
        ontologyService.editOntology(doprava, edit);

        List<String> warnings = awaitWarnings(w -> w.size() >= 2);
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .contains("ISMD vocabulary " + logistikaGraph, "2 reference(s)"));
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .contains("from NKD: 1 reference(s)", "https://slovník.gov.cz/jiný/pojem/x -> " + auto));
        List<RenameEvent> events = renameEvents.findByOldIriInOrderByRenamedAtAscIdAsc(List.of(dopravaGraph, auto));
        assertThat(events).extracting(RenameEvent::getEntityType, RenameEvent::getOldName, RenameEvent::getNewName)
                .containsExactlyInAnyOrder(tuple(RenamedEntityType.VOCABULARY, "Doprava", "Silnice"),
                        tuple(RenamedEntityType.CONCEPT, "Auto", "Auto"));
        assertThat(events).allSatisfy(event -> {
            assertThat(event.getCause()).isEqualTo(RenameCause.VOCABULARY_RENAME);
            assertThat(event.getGraphName()).isEqualTo(event.getEntityType() == RenamedEntityType.VOCABULARY
                    ? event.getNewIri() : event.getNewIri().substring(0, event.getNewIri().indexOf("/pojem/")));
            assertThat(event.getRenamedAt()).isEqualTo(events.get(0).getRenamedAt());
        });
    }

    @Test
    void anEditThatKeepsTheIri_checksNothing() throws Exception {
        Long autoId = createClass("Auto");
        referFromLogistika(logistikaGraph + "/pojem/náklad", iriOf(autoId));

        ClassConceptEditModel edit = new ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setNameModel(Texts.name("en", "Car"));
        conceptService.editConcept(autoId, edit);

        Thread.sleep(300);
        assertThat(loggedEvents()).isEmpty();
        assertThat(renameEvents.findByOldIriInOrderByRenamedAtAscIdAsc(List.of(iriOf(autoId)))).isEmpty();
    }

    @Test
    void theConceptImpact_namesTheNewIriAndWhoPointsAtTheOldOne() {
        Long autoId = createClass("Auto");
        String oldIri = iriOf(autoId);
        referFromLogistika(logistikaGraph + "/pojem/náklad", oldIri);
        referFromLogistika(logistikaGraph + "/pojem/zásilka", oldIri);

        RenameImpactDto found = impact.forConcept(autoId, name("Automobil"));

        assertThat(found.renamed()).isTrue();
        assertThat(found.oldIri()).isEqualTo(oldIri);
        assertThat(found.newIri()).isEqualTo(dopravaGraph + "/pojem/automobil");
        assertThat(found.ismd()).singleElement().satisfies(vocabulary -> {
            assertThat(vocabulary.graphName()).isEqualTo(logistikaGraph);
            assertThat(vocabulary.slug()).isEqualTo(logistikaSlug);
            assertThat(vocabulary.name()).isEqualTo("Logistika");
            assertThat(vocabulary.references()).isEqualTo(2);
        });
        assertThat(found.nkdReferences()).isZero();
        assertThat(found.nkdAnswered()).isTrue();
        assertThat(iriOf(autoId)).as("nothing saved").isEqualTo(oldIri);
        assertThat(renameEvents.findByOldIriInOrderByRenamedAtAscIdAsc(List.of(oldIri))).isEmpty();
    }

    @Test
    void theImpact_ofANameThatKeepsTheIri_checksNothing() {
        Long autoId = createClass("Auto");

        RenameImpactDto found = impact.forConcept(autoId, Texts.name("en", "Car"));

        assertThat(found.renamed()).isFalse();
        assertThat(found.newIri()).isEqualTo(found.oldIri());
        verify(nkdSparqlClient, never()).findReferencesTo(anyCollection(), anyInt());
    }

    @Test
    void theVocabularyImpact_countsTheMovedConceptsAndASilentNkd() {
        String auto = iriOf(createClass("Auto"));
        createClass("Řidič");
        referFromLogistika(logistikaGraph + "/pojem/náklad", auto);
        when(nkdSparqlClient.findReferencesTo(anyCollection(), anyInt())).thenReturn(Optional.empty());

        RenameImpactDto found = impact.forVocabulary(doprava, name("Silnice"));

        assertThat(found.newIri()).isEqualTo("https://example.org/silnice");
        assertThat(found.movedConcepts()).isEqualTo(2);
        assertThat(found.ismd()).singleElement().extracting(RenameImpactDto.ReferencingVocabularyDto::references)
                .isEqualTo(1);
        assertThat(found.nkdAnswered()).isFalse();
    }

    @Test
    void afterARename_theOtherVocabularyReadsItsReferenceOnTheOldIri() {
        Long autoId = createClass("Auto");
        String oldIri = iriOf(autoId);
        String referrer = logistikaGraph + "/pojem/náklad";
        referFromLogistika(referrer, oldIri);
        assertThat(renamedReferences.forVocabulary(logistikaSlug)).isEmpty();

        renameConcept(autoId, "Automobil");

        assertThat(renamedReferences.forVocabulary(logistikaSlug)).singleElement().satisfies(ref -> {
            assertThat(ref.referrerIri()).isEqualTo(referrer);
            assertThat(ref.property()).isEqualTo(RDFS.seeAlso.getURI());
            assertThat(ref.oldIri()).isEqualTo(oldIri);
            assertThat(ref.oldName()).isEqualTo("Auto");
            assertThat(ref.currentIri()).isEqualTo(iriOf(autoId));
            assertThat(ref.currentName()).isEqualTo("Automobil");
            assertThat(ref.vocabularyName()).isEqualTo("Doprava");
            assertThat(ref.status()).isEqualTo(RenamedReferenceStatus.RENAMED);
        });

        renameConcept(autoId, "Auto");
        assertThat(renamedReferences.forVocabulary(logistikaSlug)).as("back on the old IRI").isEmpty();
    }
}
