package com.dia.ismdtoolbackend.outbox;

import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.security.SecurityUser;
import com.dia.ismdtoolbackend.controller.ConceptController;
import com.dia.ismdtoolbackend.controller.dto.GetConceptDto;
import com.dia.ismdtoolbackend.controller.dto.WorkingCopySyncRequestDto;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyDetailModel.ConceptDetailModel;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.models.concept.PublishedConceptDeviationModel.DeviationStatus;
import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.service.NkdSnapshotEndpointService;
import com.dia.ismdtoolbackend.service.impl.ConceptServiceImpl;
import com.dia.ismdtoolbackend.service.impl.WorkingCopyDeviationTestBeans;
import com.dia.ismdtoolbackend.testsupport.pg.PgTestData;
import com.dia.ismdtoolbackend.testsupport.pg.PostgresIntegrationTestBase;
import com.dia.ismdtoolbackend.testsupport.pg.TransactionTemplateConfig;
import com.dia.ismdtoolbackend.utility.detail.OntologyDetailExtractor;
import com.dia.ismdtoolbackend.utility.published.WorkingCopySyncFields;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.sys.JenaSystem;
import org.apache.jena.vocabulary.RDF;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static com.dia.ismdtoolbackend.constants.VocabularyConstants.OFN_NAMESPACE;
import static com.dia.ismdtoolbackend.constants.VocabularyConstants.TYP_OBSAHU;
import static com.dia.ismdtoolbackend.constants.VocabularyConstants.ZPUSOB_SDILENI;
import static com.dia.ismdtoolbackend.constants.VocabularyConstants.ZPUSOB_ZISKANI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * NKD values that a working-copy sync takes over, through the real controller, editor, validator, outbox and
 * deviation service. The twin is the local concept's own RDF with NKD's values put in, so a value only
 * counts as synced when the deviation is gone afterwards.
 */
@DataJpaTest
@org.junit.jupiter.api.extension.ExtendWith(com.dia.ismdtoolbackend.testsupport.security.SignedInAdmin.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("junit")
@Import({WorkingCopySyncReadAfterCommitIntegrationTest.Beans.class, WorkingCopyDeviationTestBeans.class,
        TransactionTemplateConfig.class, PgTestData.class,
        com.dia.ismdtoolbackend.config.JpaAuditingConfig.class})
@EntityScan(basePackageClasses = {OutboxEntry.class, ConceptMetadataEntity.class})
@EnableJpaRepositories(basePackageClasses = {OutboxEntryRepository.class, ConceptMetadataRepository.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class WorkingCopySyncNkdValuesIntegrationTest extends PostgresIntegrationTestBase {

    private static final String GRAPH = "https://slovnik.gov.cz/g";
    private static final String USER = "user123";
    private static final String PROVISION =
            "https://opendata.eselpoint.gov.cz/esel-esb/eli/cz/sb/2000/361/2024-11-01/dokument/norma/cast_1/hlava_4/par_121";
    private static final String ITEMS = "https://data.dia.gov.cz/zdroj/číselníky/";

    @Autowired private ConceptMetadataRepository conceptMetadataRepository;
    @Autowired private TransactionTemplate txTemplate;
    @Autowired private ConceptServiceImpl service;
    @Autowired private InMemoryTdb2 tdb2;
    @Autowired private OntologyDetailExtractor detailExtractor;
    @MockitoBean private NkdSparqlClient nkdSparqlClient;
    @Autowired private PgTestData data;
    @Autowired private CacheManager cacheManager;

    private ConceptController controller;
    private Long conceptId;
    private String slug;
    private String iri;

    @BeforeAll
    static void initJena() {
        JenaSystem.init();
    }

    @BeforeEach
    void setUp() {
        data.createOntology("g-ontology", GRAPH, USER, false);
        tdb2.reset();
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
        controller = new ConceptController(service, mock(NkdSnapshotEndpointService.class));
    }

    /** A class made a working copy: published, its twin set by {@link #twin}. */
    private void workingCopy(Consumer<ClassConceptModel> local) {
        ClassConceptModel model = new ClassConceptModel();
        model.setConceptType("třída");
        model.setOntologyGraphName(GRAPH);
        model.setNamespace(GRAPH);
        NameModel name = new NameModel();
        name.setName(Map.of("cs", "Alpha"));
        model.setNameModel(name);
        local.accept(model);
        service.createConcept(model, USER);

        ConceptMetadataEntity row = conceptMetadataRepository.findAll().get(0);
        conceptId = row.getId();
        slug = row.getSlug();
        iri = row.getConceptIri();
        txTemplate.executeWithoutResult(tx -> {
            ConceptMetadataEntity managed = conceptMetadataRepository.findById(conceptId).orElseThrow();
            managed.setIsPublished(true);
            conceptMetadataRepository.save(managed);
        });
    }

    /** The NKD twin: the local concept's RDF changed by {@code nkd}. */
    private void twin(Consumer<Resource> nkd) {
        Model copy = tdb2.fetchGraph(GRAPH);
        nkd.accept(copy.getResource(iri));
        ConceptDetailModel twin = detailExtractor.extractConceptDetail(detailExtractor.applyOFNTransformations(copy), iri);
        when(nkdSparqlClient.fetchPublishedConcept(anyString())).thenReturn(Optional.of(twin));
    }

    private GetConceptDto sync(String... fields) {
        return controller.syncWorkingCopy(conceptId, new WorkingCopySyncRequestDto(List.of(fields)),
                new SecurityUser(USER, "User", List.of())).getBody().getData();
    }

    private static void replace(Resource concept, String predicate, String object) {
        var property = concept.getModel().createProperty(predicate);
        concept.removeAll(property);
        if (object != null) {
            concept.addProperty(property, concept.getModel().createResource(object));
        }
    }

    private static void swapType(Resource concept, String from, String to) {
        Model model = concept.getModel();
        assertThat(concept.hasProperty(RDF.type, model.createResource(from))).as("local type %s", from).isTrue();
        model.remove(concept, RDF.type, model.createResource(from));
        if (to != null) {
            concept.addProperty(RDF.type, model.createResource(to));
        }
    }

    private void assertFaithfulCopy(GetConceptDto response) {
        assertThat(response.getPublishedConceptDeviationModel().getStatus()).isEqualTo(DeviationStatus.NO_DEVIATION);
        assertThat(response.getConceptMetadata().getIsPublished()).isTrue();
    }

    @Test
    void governanceItemIris_areTakenOver() {
        workingCopy(m -> { });
        twin(c -> {
            replace(c, OFN_NAMESPACE + ZPUSOB_SDILENI, ITEMS + "způsoby-sdílení-údajů/položky/zpřístupňované-pro-výkon-agendy");
            replace(c, OFN_NAMESPACE + ZPUSOB_ZISKANI, ITEMS + "způsoby-získání-údajů/položky/jiných-agend");
            replace(c, OFN_NAMESPACE + TYP_OBSAHU, ITEMS + "typy-obsahu-údajů/položky/evidenční");
        });

        assertFaithfulCopy(sync("způsob-sdílení-údajů", "způsob-získání-údajů", "typ-obsahu-údajů"));
    }

    @Test
    void goingPublic_clearsTheProvision() {
        workingCopy(m -> {
            m.setIsPublic(false);
            m.setPrivacyProvisions(List.of(PROVISION));
        });
        twin(c -> {
            replace(c, OfnIris.USTANOVENI_NEVEREJNOST, null);
            swapType(c, OfnIris.NEVEREJNY_UDAJ, OfnIris.VEREJNY_UDAJ);
        });

        GetConceptDto response = sync(WorkingCopySyncFields.IS_PUBLIC_KEY);

        assertFaithfulCopy(response);
        assertThat(response.getConceptDetail().getPrivacyProvisions()).isEmpty();
    }

    private void publicCopy_privateTwin(String provision) {
        workingCopy(m -> m.setIsPublic(true));
        twin(c -> {
            swapType(c, OfnIris.VEREJNY_UDAJ, OfnIris.NEVEREJNY_UDAJ);
            replace(c, OfnIris.USTANOVENI_NEVEREJNOST, provision);
        });
    }

    @Test
    void goingPrivate_withTheProvision_isTakenOver() {
        publicCopy_privateTwin(PROVISION);

        GetConceptDto response = sync(WorkingCopySyncFields.IS_PUBLIC_KEY, WorkingCopySyncFields.PRIVACY_PROVISIONS_KEY);

        assertFaithfulCopy(response);
        assertThat(response.getConceptDetail().getPrivacyProvisions()).containsExactly(PROVISION);
    }

    @Test
    void goingPrivate_withoutTheProvision_isRefused() {
        publicCopy_privateTwin(PROVISION);

        assertThatThrownBy(() -> sync(WorkingCopySyncFields.IS_PUBLIC_KEY))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining("vyberte k převzetí i ustanovení");
    }

    @Test
    void goingPrivate_withAProvisionThatFailsTheRules_isRefusedAsNkdValues() {
        publicCopy_privateTwin("https://www.e-sbirka.cz/eli/cz/sb/2000/129/2026-01-01/dokument/norma/hlava_1/dil_1/par_1/odst_3");

        assertThatThrownBy(() -> sync(WorkingCopySyncFields.IS_PUBLIC_KEY, WorkingCopySyncFields.PRIVACY_PROVISIONS_KEY))
                .isInstanceOf(ConceptValidationException.class)
                .hasMessageStartingWith("Hodnoty převzaté z NKD nelze uložit: ")
                .hasMessageContaining("není kanonické e-Sbírka ELI IRI");
        assertThat(conceptMetadataRepository.findById(conceptId).orElseThrow().getIsPublished()).isTrue();
    }

    @Test
    void roleTheTwinLacks_isCleared() {
        workingCopy(m -> m.setType("objekt"));
        twin(c -> swapType(c, OfnIris.TYP_OBJEKTU_PRAVA, null));

        assertFaithfulCopy(sync(WorkingCopySyncFields.OBJECT_SUBJECT_TYPE_KEY));
    }

    @Test
    void twinWithBothRoles_isRefused() {
        workingCopy(m -> m.setType("subjekt"));
        twin(c -> c.addProperty(RDF.type, c.getModel().createResource(OfnIris.TYP_OBJEKTU_PRAVA)));

        assertThatThrownBy(() -> sync(WorkingCopySyncFields.OBJECT_SUBJECT_TYPE_KEY))
                .isInstanceOf(OntologyValidationException.class)
                .hasMessageContaining("současně typem objektu i typem subjektu");
    }
}
