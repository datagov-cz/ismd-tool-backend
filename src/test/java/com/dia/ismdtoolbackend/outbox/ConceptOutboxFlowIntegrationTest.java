package com.dia.ismdtoolbackend.outbox;

import com.dia.ismdtoolbackend.utility.validation.ConceptInputValidator;
import org.junit.jupiter.api.extension.ExtendWith;
import com.dia.ismdtoolbackend.testsupport.security.SignedInAdmin;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import com.dia.ismdtoolbackend.models.concept.PropertyConceptModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.models.concept.ConceptCreateModel;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.service.impl.ConceptServiceImpl;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowIT;
import com.dia.ismdtoolbackend.testsupport.pg.OutboxFlowTestBase;
import com.dia.ismdtoolbackend.testsupport.pg.PgTestData;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Review #8(c) — the end-to-end seam: the REAL {@link ConceptServiceImpl} (real editor/creator/mapper,
 * real PG repos via Testcontainers, real outbox beans + in-mem TDB2),
 * driven through the actual enqueue → drain → apply flow. The headline case is **create → rename**:
 * the #4 fix keys both rows on the pre-edit IRI (same aggregate), so the rename's DELETE of old-IRI
 * triples can never apply before the create's INSERT of them.
 *
 * <p>Beans are Spring-managed ({@link OutboxFlowIT}) so {@code @Transactional}/REQUIRES_NEW on
 * the service and relay are actually proxied — hand-{@code new}'d beans would skip the proxies and the
 * after-commit nudge's REQUIRES_NEW drain would fail with "no transaction". Peripheral read-path deps
 * are mocked. No ambient test transaction: the service methods run in their OWN boundary so the
 * after-commit nudge fires on a real commit.
 */
@OutboxFlowIT
@ExtendWith(SignedInAdmin.class)
class ConceptOutboxFlowIntegrationTest extends OutboxFlowTestBase {

    private static final String GRAPH = "https://slovnik.gov.cz/g";
    private static final String USER = "user123";

    @Autowired private ConceptMetadataRepository conceptMetadataRepository;
    @Autowired private OutboxEntryRepository outboxRepository;
    @Autowired private ConceptServiceImpl service;
    @Autowired private PgTestData data;

    @BeforeEach
    void setUp() {
        // The FK target ontology row (createMetadataEntity requires it).
        data.createOntology("g-ontology", GRAPH, USER, false);
    }

    private ClassConceptModel classModel(String name) {
        ClassConceptModel m = new ClassConceptModel();
        m.setConceptType("třída");
        m.setType("objekt"); // ConceptCreator.addSpecificClassType requires a non-null type
        m.setOntologyGraphName(GRAPH);
        m.setNamespace(GRAPH);
        NameModel nm = new NameModel();
        Map<String, String> names = new HashMap<>();
        names.put("cs", name);
        nm.setName(names);
        m.setNameModel(nm);
        return m;
    }

    @Test
    void bulkCreate_allValid_persistsEveryConcept() {
        service.createConcepts(List.of(classModel("Alpha"), classModel("Beta")), USER);

        List<ConceptMetadataEntity> rows = conceptMetadataRepository.findAll();
        assertThat(rows).hasSize(2);
        Model graph = tdb2.dataset().getNamedModel(GRAPH);
        assertThat(rows).allSatisfy(row ->
                assertThat(graph.containsResource(graph.getResource(row.getConceptIri()))).isTrue());
    }

    @Test
    void bulkCreate_failingItem_persistsNothing() {
        List<ConceptCreateModel> batch = List.of(classModel("Alpha"), classModel("Beta"), classModel("Alpha"));

        assertThatThrownBy(() -> service.createConcepts(batch, USER))
                .isInstanceOf(ConceptValidationException.class);

        assertThat(conceptMetadataRepository.count()).as("no metadata row survives the failed batch").isZero();
        assertThat(outboxRepository.count()).as("no RDF write is queued").isZero();
        assertThat(tdb2.dataset().getNamedModel(GRAPH).isEmpty()).as("nothing reached TDB2").isTrue();
    }

    // ---- references into the vocabulary's own namespace must name one of its concepts ----------------

    private static final String GHOST = GRAPH + "/pojem/duch";

    private ClassConceptModel classUnder(String name, String broader) {
        ClassConceptModel m = classModel(name);
        m.setBroaderConcept(List.of(broader));
        return m;
    }

    private com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel broaderEdit(List<String> broader) {
        var edit = new com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel();
        edit.setConceptType("třída");
        edit.setBroaderConcept(broader);
        return edit;
    }

    private Long idOf(String name) {
        return conceptMetadataRepository.findAll().stream()
                .filter(row -> name.equals(row.getConceptName())).findFirst().orElseThrow().getId();
    }

    @Test
    void create_referringToAMissingOwnConcept_isRefused_andPersistsNothing() {
        assertThatThrownBy(() -> service.createConcept(classUnder("Alpha", GHOST), USER))
                .isInstanceOf(ConceptValidationException.class)
                .hasMessageContaining("broaderConcept='" + GHOST + "'")
                .hasMessageContaining(ConceptInputValidator.REASON_UNKNOWN_CONCEPT);

        assertThat(conceptMetadataRepository.count()).isZero();
        assertThat(outboxRepository.count()).isZero();
    }

    @Test
    void create_referringToAnotherVocabulary_isNotChecked() {
        service.createConcept(classUnder("Alpha", "https://slovnik.gov.cz/jiny/pojem/cizi"), USER);

        assertThat(conceptMetadataRepository.count()).isEqualTo(1);
    }

    /** A request's concepts may refer to each other in any order: the check runs once their rows exist. */
    @Test
    void bulkCreate_mayReferToALaterConceptOfTheSameRequest() {
        service.createConcepts(List.of(classUnder("Alpha", GRAPH + "/pojem/beta"), classModel("Beta")), USER);

        assertThat(conceptMetadataRepository.count()).isEqualTo(2);
    }

    @Test
    void bulkCreate_withOneUnknownReference_persistsNothing() {
        assertThatThrownBy(() -> service.createConcepts(List.of(classModel("Beta"), classUnder("Alpha", GHOST)), USER))
                .isInstanceOf(ConceptValidationException.class);

        assertThat(conceptMetadataRepository.count()).isZero();
        assertThat(outboxRepository.count()).isZero();
    }

    @Test
    void edit_addingAReferenceToADeletedOwnConcept_isRefused_andWritesNothing() {
        service.createConcepts(List.of(classModel("Alpha"), classModel("Beta")), USER);
        String beta = conceptMetadataRepository.findById(idOf("Beta")).orElseThrow().getConceptIri();
        service.deleteConcept(idOf("Beta"));
        Long alpha = idOf("Alpha");
        long queued = outboxRepository.count();

        assertThatThrownBy(() -> service.editConcept(alpha, broaderEdit(List.of(beta))))
                .isInstanceOf(ConceptValidationException.class)
                .hasMessageContaining("broaderConcept='" + beta + "'");

        assertThat(outboxRepository.count()).as("no RDF write is queued").isEqualTo(queued);
    }

    /** A full-snapshot edit resends what it read, so a reference the concept already holds is not judged. */
    @Test
    void edit_resendingAReferenceTheConceptAlreadyHolds_passes() {
        service.createConcept(classModel("Alpha"), USER);
        ConceptMetadataEntity alpha = conceptMetadataRepository.findAll().get(0);
        Model graph = tdb2.dataset().getNamedModel(GRAPH);
        graph.add(graph.getResource(alpha.getConceptIri()), org.apache.jena.vocabulary.RDFS.subClassOf,
                graph.getResource(GHOST));

        service.editConcept(alpha.getId(), broaderEdit(List.of(GHOST)));

        Model after = tdb2.dataset().getNamedModel(GRAPH);
        assertThat(after.contains(after.getResource(alpha.getConceptIri()),
                org.apache.jena.vocabulary.RDFS.subClassOf, after.getResource(GHOST))).isTrue();
    }

    private static final String CODE_LIST = "https://data.mvcr.gov.cz/zdroj/číselníky/sdílený";

    private ClassConceptModel classWithCodeList(String name, String dataset) {
        ClassConceptModel m = classModel(name);
        m.setCodeListIri(CODE_LIST);
        m.setCodeListDataset(dataset);
        return m;
    }

    private List<String> storedDatasets() {
        return tdb2.fetchCodeListDatasets(CODE_LIST, GRAPH);
    }

    @Test
    void createWithAStoredCodeList_replacesItsDataset() {
        service.createConcept(classWithCodeList("Alpha", "https://data.gov.cz/zdroj/datové-sady/stara"), USER);

        service.createConcept(classWithCodeList("Beta", "https://data.gov.cz/zdroj/datové-sady/nova"), USER);

        assertThat(storedDatasets()).containsExactly("https://data.gov.cz/zdroj/datové-sady/nova");
    }

    @Test
    void deleteConcept_removesItsCodeListWithTheLastLink() {
        String dataset = "https://data.gov.cz/zdroj/datové-sady/stara";
        service.createConcept(classWithCodeList("Alpha", dataset), USER);
        service.createConcept(classWithCodeList("Beta", dataset), USER);
        List<Long> ids = conceptMetadataRepository.findAll().stream().map(ConceptMetadataEntity::getId).toList();

        service.deleteConcept(ids.get(0));
        assertThat(storedDatasets()).containsExactly(dataset);

        service.deleteConcept(ids.get(1));
        assertThat(storedDatasets()).isEmpty();
    }

    private PropertyConceptModel propertyOf(String name, String domain) {
        PropertyConceptModel m = new PropertyConceptModel();
        m.setConceptType("vlastnost");
        m.setOntologyGraphName(GRAPH);
        m.setNamespace(GRAPH);
        m.setDomain(domain);
        NameModel nm = new NameModel();
        nm.setName(new HashMap<>(Map.of("cs", name)));
        m.setNameModel(nm);
        return m;
    }

    @Test
    void deleteConcept_takesThePropertiesWhoseDomainItIs() {
        service.createConcept(classModel("Alpha"), USER);
        String alpha = conceptMetadataRepository.findById(idOf("Alpha")).orElseThrow().getConceptIri();
        service.createConcept(propertyOf("SPZ", alpha), USER);

        service.deleteConcept(idOf("Alpha"));

        assertThat(conceptMetadataRepository.count()).isZero();
        assertThat(tdb2.dataset().getNamedModel(GRAPH).isEmpty()).isTrue();
    }

    /**
     * What goes with a concept is read from the graph, so a property still queued (here: failed) would be
     * missed and left pointing at nothing. The delete waits for it instead.
     */
    @Test
    void deleteConcept_whileAWriteOfTheGraphIsUnapplied_isRefused_andChangesNothing() {
        service.createConcept(classModel("Alpha"), USER);
        String alpha = conceptMetadataRepository.findById(idOf("Alpha")).orElseThrow().getConceptIri();
        service.createConcept(propertyOf("SPZ", alpha), USER);
        String spz = conceptMetadataRepository.findById(idOf("SPZ")).orElseThrow().getConceptIri();
        OutboxEntry stuck = outboxRepository.findAll().stream()
                .filter(row -> spz.equals(row.getAggregateIri())).findFirst().orElseThrow();
        stuck.setStatus(OutboxStatus.FAILED);
        outboxRepository.save(stuck);
        Model graph = tdb2.dataset().getNamedModel(GRAPH);
        graph.removeAll(graph.getResource(spz), null, (RDFNode) null);
        long queued = outboxRepository.count();

        assertThatThrownBy(() -> service.deleteConcept(idOf("Alpha")))
                .isInstanceOf(OntologyCreationConflictException.class);

        assertThat(conceptMetadataRepository.count()).as("Alpha and SPZ both stay").isEqualTo(2);
        assertThat(outboxRepository.count()).as("no delete is queued").isEqualTo(queued);
    }

    @Test
    void deleteConcept_graphMissing_stillRemovesMetadata() {
        service.createConcept(classModel("Alpha"), USER);
        Long id = conceptMetadataRepository.findAll().get(0).getId();
        tdb2.reset();

        String iri = conceptMetadataRepository.findById(id).orElseThrow().getConceptIri();

        service.deleteConcept(id);

        assertThat(conceptMetadataRepository.count()).isZero();
        assertThat(outboxRows()).containsExactly(
                tuple(OutboxOperation.UPSERT_CONCEPT, iri, OutboxStatus.DONE),
                tuple(OutboxOperation.DELETE_CONCEPTS, iri, OutboxStatus.DONE));
    }

    @Test
    void deleteConcept_conceptAbsentFromPopulatedGraph_removesOnlyItsMetadata() {
        service.createConcept(classModel("Alpha"), USER);
        service.createConcept(classModel("Beta"), USER);
        ConceptMetadataEntity alpha = conceptMetadataRepository.findAll().stream()
                .filter(row -> row.getConceptIri().endsWith("alpha")).findFirst().orElseThrow();
        ConceptMetadataEntity beta = conceptMetadataRepository.findAll().stream()
                .filter(row -> row.getConceptIri().endsWith("beta")).findFirst().orElseThrow();
        tdb2.deleteConceptsFromGraph(List.of(alpha.getConceptIri()), GRAPH);

        service.deleteConcept(alpha.getId());

        assertThat(conceptMetadataRepository.findAll()).extracting(ConceptMetadataEntity::getId)
                .containsExactly(beta.getId());
        Model graph = tdb2.dataset().getNamedModel(GRAPH);
        assertThat(graph.containsResource(graph.getResource(beta.getConceptIri()))).isTrue();
        assertThat(outboxRows()).containsExactly(
                tuple(OutboxOperation.UPSERT_CONCEPT, alpha.getConceptIri(), OutboxStatus.DONE),
                tuple(OutboxOperation.UPSERT_CONCEPT, beta.getConceptIri(), OutboxStatus.DONE),
                tuple(OutboxOperation.DELETE_CONCEPTS, alpha.getConceptIri(), OutboxStatus.DONE));
    }

    @Test
    void createThenRename_throughRealService_ordersCorrectly_noLostConcept() {
        // CREATE: the synchronous after-commit nudge drains, so the concept lands in TDB2.
        service.createConcept(classModel("Alpha"), USER);
        ConceptMetadataEntity row = conceptMetadataRepository.findAll().get(0);
        Long id = row.getId();
        String oldIri = row.getConceptIri();
        Model afterCreate = tdb2.dataset().getNamedModel(GRAPH);
        assertThat(afterCreate.containsResource(afterCreate.getResource(oldIri)))
                .as("create's nudge drained the concept into TDB2").isTrue();

        // RENAME: rename to a new IRI. The outbox row keys on the PRE-EDIT (old) IRI — same
        // aggregate as the create — so ordering holds and the rename relocates old→new in TDB2.
        com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel rename =
                new com.dia.ismdtoolbackend.models.concept.ClassConceptEditModel();
        rename.setConceptType("třída");
        NameModel nm = new NameModel();
        Map<String, String> names = new HashMap<>();
        names.put("cs", "Beta");
        nm.setName(names);
        rename.setNameModel(nm);

        service.editConcept(id, rename);

        String newIri = conceptMetadataRepository.findById(id).orElseThrow().getConceptIri();
        assertThat(newIri).as("rename changed the IRI").isNotEqualTo(oldIri);

        Model g = tdb2.dataset().getNamedModel(GRAPH);
        assertThat(g.containsResource(g.getResource(newIri))).as("new IRI present in TDB2").isTrue();
        assertThat(g.listStatements(g.getResource(oldIri), null, (RDFNode) null).hasNext())
                .as("old IRI fully relocated, not left behind").isFalse();
        assertThat(g.size()).as("concept survived the rename").isGreaterThan(0);

        // Both outbox rows applied (DONE) and keyed on the SAME aggregate (the old IRI) — the #4 fix.
        assertThat(outboxRows()).containsExactly(
                tuple(OutboxOperation.UPSERT_CONCEPT, oldIri, OutboxStatus.DONE),
                tuple(OutboxOperation.UPSERT_CONCEPT, oldIri, OutboxStatus.DONE));
    }

    /** Every outbox row as (operation, aggregate, status), in enqueue order. */
    private List<Tuple> outboxRows() {
        return outboxRepository.findAll().stream()
                .sorted(Comparator.comparing(OutboxEntry::getId))
                .map(e -> tuple(e.getOperation(), e.getAggregateIri(), e.getStatus()))
                .toList();
    }
}
