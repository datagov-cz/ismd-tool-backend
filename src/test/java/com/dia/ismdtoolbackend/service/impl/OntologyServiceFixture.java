package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.audit.DeleteAuditWriter;
import com.dia.ismdtoolbackend.client.NkdSparqlClient;
import com.dia.ismdtoolbackend.config.NkdConfig;
import com.dia.ismdtoolbackend.mapper.ConceptMetadataMapper;
import com.dia.ismdtoolbackend.mapper.ConceptMetadataMapperImpl;
import com.dia.ismdtoolbackend.mapper.OntologyMetadataMapper;
import com.dia.ismdtoolbackend.mapper.OntologyMetadataMapperImpl;
import com.dia.ismdtoolbackend.ofn.OfnWriteGate;
import com.dia.ismdtoolbackend.outbox.OutboxEntryRepository;
import com.dia.ismdtoolbackend.outbox.OutboxRelayTrigger;
import com.dia.ismdtoolbackend.outbox.GraphWriteLock;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.repository.DiagramEdgeRepository;
import com.dia.ismdtoolbackend.repository.DiagramNodeRepository;
import com.dia.ismdtoolbackend.repository.DiagramPendingEditRepository;
import com.dia.ismdtoolbackend.repository.CommentRepository;
import com.dia.ismdtoolbackend.repository.DiagramRepository;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.NkdConceptSnapshotRepository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.repository.ValidationReportRepository;
import com.dia.ismdtoolbackend.service.NkdDetailService;
import com.dia.ismdtoolbackend.service.NkdSnapshotService;
import com.dia.ismdtoolbackend.service.snapshot.NkdSnapshotWarmer;
import com.dia.ismdtoolbackend.utility.detail.OntologyDetailExtractor;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import com.dia.ismdtoolbackend.utility.published.PublishedResourceUtil;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;

import static org.mockito.Mockito.mock;

/**
 * Builds an {@link OntologyServiceImpl}, or one of its operation classes, for tests. Every collaborator is a mock unless a
 * test replaces it, and a test reads its mocks from here, so it can only stub what the service really uses.
 * Create the fixture in {@code @BeforeEach}: mocks made there are covered by the Mockito extension's strict stubs.
 */
@Getter
@Setter
@Accessors(fluent = true, chain = true)
public final class OntologyServiceFixture {

    private OntologyMetadataRepository ontologyMetadataRepository = mock(OntologyMetadataRepository.class);
    private MetadataTouchService metadataTouchService = mock(MetadataTouchService.class);
    private ConceptMetadataRepository conceptMetadataRepository = mock(ConceptMetadataRepository.class);
    private ValidationReportRepository validationReportRepository = mock(ValidationReportRepository.class);
    private JenaTDB2Repository jenaTDB2Repository = mock(JenaTDB2Repository.class);
    private CommentRepository commentRepository = mock(CommentRepository.class);
    /** Real mappers: generated and pure, so a test asserts what the mapping really produces. */
    private OntologyMetadataMapper ontologyMetadataMapper = new OntologyMetadataMapperImpl();
    private ConceptMetadataMapper conceptMetadataMapper = new ConceptMetadataMapperImpl();
    private OntologyEditor ontologyEditor = mock(OntologyEditor.class);
    private OntologyDetailExtractor detailExtractor = mock(OntologyDetailExtractor.class);
    private PublishedResourceUtil deviationChecker = mock(PublishedResourceUtil.class);
    private OutboxWriter outboxWriter = mock(OutboxWriter.class);
    private OutboxEntryRepository outboxRepository = mock(OutboxEntryRepository.class);
    private OutboxRelayTrigger outboxRelayTrigger = mock(OutboxRelayTrigger.class);
    DiagramRepository diagramRepository = mock(DiagramRepository.class);
    DeleteAuditWriter deleteAuditWriter = mock(DeleteAuditWriter.class);
    private NkdConceptSnapshotRepository nkdSnapshotRepository = mock(NkdConceptSnapshotRepository.class);
    private NkdSnapshotWarmer nkdSnapshotWarmer = mock(NkdSnapshotWarmer.class);
    private NkdSnapshotService nkdSnapshotService = mock(NkdSnapshotService.class);
    private NkdDetailService nkdDetailService = mock(NkdDetailService.class);
    private NkdConfig nkdConfig = new NkdConfig();
    /** Real: pure, so every create and edit test also passes the OFN safety net. */
    private OfnWriteGate ofnWriteGate = OntologyUploadServiceFixture.ofnWriteGate();
    /** A mock: the real one needs a transaction. */
    private VocabularyLock vocabularyLock = mock(VocabularyLock.class);
    /** A mock: the real one needs a transaction. */
    private GraphWriteLock graphWriteLock = mock(GraphWriteLock.class);
    RenamedIriReferences renamedIriReferences = mock(RenamedIriReferences.class);
    private DiagramNodeRepository diagramNodeRepository = mock(DiagramNodeRepository.class);
    private DiagramEdgeRepository diagramEdgeRepository = mock(DiagramEdgeRepository.class);
    private DiagramPendingEditRepository diagramPendingEditRepository = mock(DiagramPendingEditRepository.class);
    private NkdSparqlClient nkdSparqlClient = mock(NkdSparqlClient.class);
    /** Over a mock manager the write runs without a transaction; PG tests pass one over the real manager. */
    private ConceptWriteTransaction writeTransaction =
            new ConceptWriteTransaction(mock(org.springframework.transaction.PlatformTransactionManager.class));

    public OntologyServiceImpl build() {
        return new OntologyServiceImpl(createOperation(), editOperation(), deleteOperation(), detailReader(),
                metadataReader(), new OntologyTurtleExport(jenaTDB2Repository), writeTransaction);
    }

    OntologyMetadataEnricher metadataEnricher() {
        return new OntologyMetadataEnricher(jenaTDB2Repository, ontologyMetadataMapper, conceptMetadataRepository);
    }

    OntologyCreateOperation createOperation() {
        return new OntologyCreateOperation(ontologyMetadataRepository, conceptMetadataRepository,
                ontologyMetadataMapper, outboxWriter, outboxRelayTrigger, metadataEnricher(), ofnWriteGate,
                nkdLinkReconciler(), vocabularyLock);
    }

    NkdLinkReconciler nkdLinkReconciler() {
        return new NkdLinkReconciler(conceptMetadataRepository, nkdSparqlClient, nkdSnapshotService,
                new com.dia.ismdtoolbackend.service.snapshot.NkdLinkDetector());
    }

    OntologyEditOperation editOperation() {
        return new OntologyEditOperation(ontologyMetadataRepository, conceptMetadataRepository, jenaTDB2Repository,
                ontologyEditor, metadataTouchService, ontologyMetadataMapper, metadataEnricher(),
                new InitialGraphGuard(outboxRepository), ofnWriteGate, vocabularyLock, graphWriteLock, renameRows(),
                renamedIriReferences);
    }

    VocabularyRenameRows renameRows() {
        return new VocabularyRenameRows(ontologyMetadataRepository, conceptMetadataRepository, nkdSnapshotRepository,
                new DiagramIriMover(diagramNodeRepository, diagramEdgeRepository, diagramPendingEditRepository));
    }

    OntologyDeleteOperation deleteOperation() {
        return new OntologyDeleteOperation(ontologyMetadataRepository, conceptMetadataRepository,
                validationReportRepository, nkdSnapshotService, outboxWriter, outboxRelayTrigger,
                new InitialGraphGuard(outboxRepository), diagramRepository, commentRepository, deleteAuditWriter);
    }

    OntologyDetailReader detailReader() {
        return new OntologyDetailReader(ontologyMetadataRepository, conceptMetadataRepository, jenaTDB2Repository,
                commentRepository, ontologyMetadataMapper, conceptMetadataMapper, detailExtractor,
                deviationChecker, nkdSnapshotRepository, nkdSnapshotWarmer, nkdConfig, nkdDetailService,
                metadataEnricher());
    }

    OntologyMetadataReader metadataReader() {
        return new OntologyMetadataReader(ontologyMetadataRepository, ontologyMetadataMapper, metadataEnricher());
    }
}
