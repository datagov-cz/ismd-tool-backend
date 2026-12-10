package com.dia.ismdtoolbackend.controller;

import com.dia.ismdtoolbackend.enums.ErrorCode;
import com.dia.ismdtoolbackend.controller.dto.ResolveConceptsRequest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.ParameterizedTest;
import com.dia.ismdtoolbackend.utility.paging.PageParams;
import com.dia.ismdtoolbackend.models.OntologyListSort;
import com.dia.ismdtoolbackend.models.OntologyListQuery;
import com.dia.ismdtoolbackend.controller.dto.PageDto;
import com.dia.ismdtoolbackend.exception.RdfDataMissingException;
import com.dia.ismdtoolbackend.models.OntologyRef;
import com.dia.ismdtoolbackend.controller.dto.OntologyUploadResultDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyDetailMetadataDto;
import com.dia.ismdtoolbackend.controller.dto.OntologySummaryDto;
import com.dia.ismdtoolbackend.client.ValidationClient;
import com.dia.ismdtoolbackend.config.ValidationConfig;
import com.dia.ismdtoolbackend.config.security.WithMockSecurityUser;
import com.dia.ismdtoolbackend.controller.dto.GetOntologyDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsResponseDto;
import com.dia.ismdtoolbackend.exception.OntologyCreationConflictException;
import static com.dia.ismdtoolbackend.support.VocabularyCreationRequests.sample;
import com.dia.ismdtoolbackend.controller.dto.OntologyIriCheckResponseDto;
import com.dia.ismdtoolbackend.controller.dto.MinimalConceptDto;
import com.dia.ismdtoolbackend.controller.dto.MissingConceptDto;
import com.dia.ismdtoolbackend.controller.dto.ResolvedConceptDto;
import com.dia.ismdtoolbackend.enums.NormalizeMode;
import com.dia.ismdtoolbackend.enums.SearchSource;
import com.dia.ismdtoolbackend.exception.EmptyFileException;
import com.dia.ismdtoolbackend.exception.InSchemeDecisionRequiredException;
import com.dia.ismdtoolbackend.exception.NkdResourceNotFoundException;
import com.dia.ismdtoolbackend.exception.OfnConformanceException;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.ofn.ConformanceIssue;
import com.dia.ismdtoolbackend.exception.UnsupportedRdfFormatException;
import com.dia.ismdtoolbackend.models.*;
import com.dia.ismdtoolbackend.service.impl.ReferencedConceptResolutionEngine;
import com.dia.ismdtoolbackend.service.OntologyDownloadService;
import com.dia.ismdtoolbackend.service.OntologyService;
import com.dia.ismdtoolbackend.service.OntologyUploadService;
import com.dia.ismdtoolbackend.service.ValidationService;
import com.dia.ismdtoolbackend.testsupport.web.ControllerSliceTest;
import com.dia.ismdtoolbackend.testsupport.web.StubOntologySecurityService;
import com.dia.ismdtoolbackend.client.validation.ValidationReportDto;
import com.dia.ismdtoolbackend.client.validation.ValidationResult;
import com.dia.ismdtoolbackend.client.validation.ValidationSeverity;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Integration tests for OntologyController with security context.
 * <p>
 * Uses @WebMvcTest to load only the web layer with Spring Security enabled.
 * Authentication is provided via @WithMockSecurityUser annotation.
 * Authorization checks (@PreAuthorize) are answered by StubOntologySecurityService.
 * <p>
 * Note: @MockitoBean replaces Spring Boot's deprecated @MockBean in these MVC
 * slice tests.
 */
@ControllerSliceTest(controllers = OntologyController.class)
class OntologyControllerTest {

    @Autowired
    private StubOntologySecurityService ontologySecurity;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private OntologyUploadService ontologyUploadService;

    @MockitoBean
    private OntologyService ontologyService;

    @MockitoBean
    private OntologyDownloadService ontologyDownloadService;

    @MockitoBean
    private ValidationService validationService;

    @MockitoBean
    private ValidationClient validationClient;

    @MockitoBean
    private ValidationConfig validationConfig;

    @MockitoBean
    private ReferencedConceptResolutionEngine referencedConceptResolutionEngine;

    @MockitoBean
    private com.dia.ismdtoolbackend.service.snapshot.NkdSnapshotWarmer nkdSnapshotWarmer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @WithMockSecurityUser(userId = "user123")
    void createWithConcepts_ReturnsCreatedAndRefMapping() throws Exception {
        var response = new OntologyCreateWithConceptsResponseDto(new OntologySummaryDto(), java.util.Map.of("driver", "https://example.org/driver"));
        when(ontologyService.createWithConcepts(any(), eq("user123"))).thenReturn(response);
        mockMvc.perform(post("/api/ontology/create-with-concepts").contentType(MediaType.APPLICATION_JSON)
                        .content(new ObjectMapper().writeValueAsString(sample())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.conceptIris.driver").value("https://example.org/driver"));
        verify(ontologyService).createWithConcepts(argThat(r -> r.classes().size() == 2 && r.attributes().size() == 1 && r.relationships().size() == 1), eq("user123"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void createWithConcepts_ConflictReturns409() throws Exception {
        when(ontologyService.createWithConcepts(any(), anyString())).thenThrow(new OntologyCreationConflictException("IRI is taken"));
        mockMvc.perform(post("/api/ontology/create-with-concepts").contentType(MediaType.APPLICATION_JSON)
                        .content(new ObjectMapper().writeValueAsString(sample())))
                .andExpect(status().isConflict());
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void createWithConcepts_RejectsMissingCollectionsAndNullTerms() throws Exception {
        var json = new ObjectMapper().valueToTree(sample());
        ((tools.jackson.databind.node.ObjectNode) json).remove("classes");
        mockMvc.perform(post("/api/ontology/create-with-concepts").contentType(MediaType.APPLICATION_JSON).content(json.toString()))
                .andExpect(status().isBadRequest());
        ((tools.jackson.databind.node.ObjectNode) json).putArray("classes").addNull();
        mockMvc.perform(post("/api/ontology/create-with-concepts").contentType(MediaType.APPLICATION_JSON).content(json.toString()))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(ontologyService);
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void checkIri_AcceptsNameAndNamespaceWithoutDescription() throws Exception {
        when(ontologyService.checkIri(any())).thenReturn(
                new OntologyIriCheckResponseDto("http://example.org/test", true, true));

        mockMvc.perform(post("/api/ontology/check-iri")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"http://example.org/","nameModel":{"name":{"cs":"Test"}}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.iri").value("http://example.org/test"))
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.available").value(true));
        verify(ontologyService).checkIri(argThat(request -> request.namespace().equals("http://example.org/")
                && request.nameModel().getName().get("cs").equals("Test")));
        verifyNoMoreInteractions(ontologyService);
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void checkIri_MissingNameModel_ReturnsBadRequest() throws Exception {
        mockMvc.perform(post("/api/ontology/check-iri")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Neplatná data v požadavku: Název je povinný."));
        verifyNoInteractions(ontologyService);
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void validationDefaultMessage_isCzechWhateverTheBrowserLanguage() throws Exception {
        mockMvc.perform(post(RESOLVE_URL)
                        .header("Accept-Language", "en")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"iris\":[\" \"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Neplatná data v požadavku: iris[0]: nesmí být prázdná"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void checkIri_InvalidIri_ReturnsFlags() throws Exception {
        when(ontologyService.checkIri(any())).thenReturn(new OntologyIriCheckResponseDto("invalid", false, false));
        mockMvc.perform(post("/api/ontology/check-iri")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"namespace":"invalid","nameModel":{"name":{"cs":"Test"}}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(false))
                .andExpect(jsonPath("$.data.available").value(false));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_Success() throws Exception {
        String userId = "user123";
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "test.ttl",
                "text/turtle",
                "@prefix owl: <http://www.w3.org/2002/07/owl#> . <http://example.org/test> a owl:Ontology .".getBytes()
        );

        OntologySummaryDto expectedMetadata = new OntologySummaryDto();
        expectedMetadata.setGraphName("file");

        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenReturn(new OntologyUploadResultDto(expectedMetadata, List.of(), List.of()));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(file))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.ontology.graphName").value("file"))
                .andExpect(jsonPath("$.data.rejectedConcepts").isArray())
                .andExpect(jsonPath("$.data.correctedIris").isArray())
                .andExpect(jsonPath("$.message").value("Slovník úspěšně nahrán: file"));

        verify(nkdSnapshotWarmer).warmGraphNow("file");
    }

    /** The upload is committed before the warm-up, so a warmer failure must not fail the request. */
    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_warmerFailure_stillReturnsOk() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle",
                "<http://example.org/test> a <http://www.w3.org/2002/07/owl#Ontology> .".getBytes());
        OntologySummaryDto saved = new OntologySummaryDto();
        saved.setGraphName("https://example.org/graph");
        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), isNull(), isNull())).thenReturn(new OntologyUploadResultDto(saved, List.of(), List.of()));
        doThrow(new org.springframework.core.task.TaskRejectedException("executor saturated"))
                .when(nkdSnapshotWarmer).warmGraphNow("https://example.org/graph");

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.ontology.graphName").value("https://example.org/graph"));

        verify(nkdSnapshotWarmer).warmGraphNow("https://example.org/graph");
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_SuccessWithoutProvidedName() throws Exception {
        String userId = "user123";
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "test.ttl",
                "text/turtle",
                "@prefix owl: <http://www.w3.org/2002/07/owl#> . <http://example.org/test> a owl:Ontology .".getBytes()
        );

        OntologySummaryDto expectedMetadata = new OntologySummaryDto();
        expectedMetadata.setGraphName("generated-graph-name");

        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenReturn(new OntologyUploadResultDto(expectedMetadata, List.of(), List.of()));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(file))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.ontology.graphName").value("generated-graph-name"))
                .andExpect(jsonPath("$.message").isString());
    }

    @Test
    @WithMockSecurityUser(userId= "user123")
    void testUploadFromFile_EmptyFile() throws Exception {
        String userId = "user123";
        MockMultipartFile emptyFile = new MockMultipartFile(
                "file",
                "empty.ttl",
                "text/turtle",
                new byte[0]
        );

        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenThrow(new EmptyFileException("Soubor je prázdný."));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(emptyFile))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Soubor je prázdný."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_UnsupportedRDFFormat() throws Exception {
        String userId = "user123";
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "test.unknown",
                "application/unknown",
                "some content".getBytes()
        );

        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenThrow(new UnsupportedRdfFormatException("RDF jazyk není podporován."));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(file))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("RDF jazyk není podporován."));
    }

    /** An unexpected service failure maps to the generic 500 without leaking its message or warming NKD. */
    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_ServiceException() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "test.ttl",
                "text/turtle",
                "invalid rdf content".getBytes()
        );

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), isNull(), isNull()))
                .thenThrow(new RuntimeException("Parse error at line 7 in /srv/tdb2"));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(file))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("Nastala neočekávaná chyba."))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("Parse error"))));

        verify(ontologyUploadService).uploadFromFile(
                argThat(f -> "test.ttl".equals(f.getOriginalFilename())), eq("user123"), isNull(), isNull());
        verifyNoInteractions(nkdSnapshotWarmer);
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_EmptyJsonLdFile() throws Exception {
        String userId = "user123";
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "test.jsonld",
                "application/ld+json",
                "".getBytes()
        );

        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenThrow(new EmptyFileException("Soubor je prázdný."));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(file))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_noFilePart_returnsBadRequest() throws Exception {
        mockMvc.perform(multipart("/api/ontology/upload")
                        .param("normalizeMode", "NORMALIZE_ALL"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Chybí povinná část požadavku 'file'."));

        verifyNoInteractions(ontologyUploadService);
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_JsonLdFormat() throws Exception {
        String userId = "user123";
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "test.jsonld",
                "application/ld+json",
                "{\"@context\":{\"owl\":\"http://www.w3.org/2002/07/owl#\"},\"@type\":\"owl:Ontology\"}".getBytes()
        );

        OntologySummaryDto expectedMetadata = new OntologySummaryDto();
        expectedMetadata.setGraphName("file");

        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenReturn(new OntologyUploadResultDto(expectedMetadata, List.of(), List.of()));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(file))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.ontology.graphName").value("file"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_missingInScheme_returns400WithDecisionPayload() throws Exception {
        String userId = "user123";
        MockMultipartFile file = new MockMultipartFile(
                "file", "test.ttl", "text/turtle",
                "@prefix owl: <http://www.w3.org/2002/07/owl#> . <http://example.org/test> a owl:Ontology .".getBytes()
        );

        String graphName = "https://slovník.gov.cz/a3791";
        String conceptIri = graphName + "/pojem/vysoká-škola";
        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenThrow(new InSchemeDecisionRequiredException(
                        graphName,
                        List.of(new MissingConceptDto(conceptIri, "vysoká škola", graphName))));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(file))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("MISSING_INSCHEME_DECISION_REQUIRED"))
                .andExpect(jsonPath("$.data.graphName").value(graphName))
                .andExpect(jsonPath("$.data.conceptsMissingInScheme[0].conceptIri").value(conceptIri))
                .andExpect(jsonPath("$.data.conceptsMissingInScheme[0].proposedInScheme").value(graphName));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_withDecisionParams_passesThroughToService() throws Exception {
        String userId = "user123";
        MockMultipartFile file = new MockMultipartFile(
                "file", "test.ttl", "text/turtle",
                "@prefix owl: <http://www.w3.org/2002/07/owl#> . <http://example.org/test> a owl:Ontology .".getBytes()
        );

        OntologySummaryDto expected = new OntologySummaryDto();
        expected.setGraphName("file");

        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenReturn(new OntologyUploadResultDto(expected, List.of(), List.of()));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(file)
                        .param("normalizeMode", "PER_CONCEPT")
                        .param("conceptsToNormalize", "https://slovník.gov.cz/a3791/pojem/x")
                        .param("conceptsToNormalize", "https://slovník.gov.cz/a3791/pojem/y"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ontology.graphName").value("file"));

        verify(ontologyUploadService).uploadFromFile(
                any(),
                eq(userId),
                eq(NormalizeMode.PER_CONCEPT),
                eq(List.of("https://slovník.gov.cz/a3791/pojem/x", "https://slovník.gov.cz/a3791/pojem/y")));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_LargeFile() throws Exception {
        String userId = "user123";
        MockMultipartFile largeFile = getMockMultipartFile();

        OntologySummaryDto expectedMetadata = new OntologySummaryDto();
        expectedMetadata.setGraphName("large-ontology");

        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenReturn(new OntologyUploadResultDto(expectedMetadata, List.of(), List.of()));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(largeFile))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.ontology.graphName").value("large-ontology"));
    }

    private static MockMultipartFile getMockMultipartFile() {
        StringBuilder largeContent = new StringBuilder();
        largeContent.append("@prefix owl: <http://www.w3.org/2002/07/owl#> .");
        largeContent.append("<http://example.org/test> a owl:Ontology .");

        for (int i = 0; i < 1000; i++) {
            largeContent.append(String.format("<http://example.org/entity%d> a owl:Class .", i));
        }

        return new MockMultipartFile(
                "file",
                "large.ttl",
                "text/turtle",
                largeContent.toString().getBytes()
        );
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_AlreadyExistsScenario() throws Exception {
        String userId = "user123";
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "test.ttl",
                "text/turtle",
                "@prefix owl: <http://www.w3.org/2002/07/owl#> . <http://example.org/test> a owl:Ontology .".getBytes()
        );

        OntologySummaryDto existingMetadata = new OntologySummaryDto();
        existingMetadata.setId(1L);
        existingMetadata.setGraphName("file");

        when(ontologyUploadService.uploadFromFile(any(), eq(userId), any(), any()))
                .thenReturn(new OntologyUploadResultDto(existingMetadata, List.of(), List.of()));

        mockMvc.perform(multipart("/api/ontology/upload")
                        .file(file))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.ontology.id").value(1))
                .andExpect(jsonPath("$.data.ontology.graphName").value("file"))
                .andExpect(jsonPath("$.message").value("Slovník úspěšně nahrán: " + "file"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_fileTooLarge_returnsSpecificStatusCodeAndMessage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyUploadFileTooLargeException("Soubor překračuje maximální povolenou velikost (10 MB)."));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("UPLOAD_FILE_TOO_LARGE"))
                .andExpect(jsonPath("$.message").value("Soubor překračuje maximální povolenou velikost (10 MB)."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_unparseableRdf_returnsSpecificStatusCodeAndMessage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyUploadParseException("Chyba při zpracování RDF souboru: [line: 1, col: 34] Undefined prefix: undeclared"));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("UPLOAD_RDF_PARSE_FAILED"))
                .andExpect(jsonPath("$.message").value("Chyba při zpracování RDF souboru: [line: 1, col: 34] Undefined prefix: undeclared"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_parseTimeout_returnsSpecificStatusCodeAndMessage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyUploadParseTimeoutException("Zpracování RDF souboru překročilo časový limit (60 s)."));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("UPLOAD_RDF_PARSE_TIMEOUT"))
                .andExpect(jsonPath("$.message").value("Zpracování RDF souboru překročilo časový limit (60 s)."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_conflictingConceptTypes_returnsBadRequestNamingTheConcepts() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyUploadConflictingTypesException(
                        List.of("https://x/y/pojem/a", "https://x/y/pojem/b")));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("UPLOAD_CONCEPT_TYPE_CONFLICT"))
                .andExpect(jsonPath("$.data[0]").value("https://x/y/pojem/a"))
                .andExpect(jsonPath("$.data[1]").value("https://x/y/pojem/b"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_uploadInProgress_returnsConflict() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyUploadInProgressException("Slovník se právě nahrává: https://x/y"));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("UPLOAD_IN_PROGRESS"))
                .andExpect(jsonPath("$.message").value("Slovník se právě nahrává: https://x/y"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_missingOntologyIri_returnsSpecificStatusCodeAndMessage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyUploadMissingIriException("Z RDF dat nelze odvodit IRI slovníku."));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("UPLOAD_ONTOLOGY_IRI_MISSING"))
                .andExpect(jsonPath("$.message").value("Z RDF dat nelze odvodit IRI slovníku."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_rdfStoreFailure_returnsSpecificStatusCodeAndMessage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyUploadRdfStoreException("Uložení slovníku do RDF úložiště (TDB2) selhalo: connection refused", new RuntimeException("connection refused")));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("UPLOAD_RDF_STORE_FAILED"))
                .andExpect(jsonPath("$.message").value(ErrorCode.UPLOAD_RDF_STORE_FAILED.getDefaultMessage()));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_metadataFailure_returnsSpecificStatusCodeAndMessage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyUploadMetadataException("Uložení metadat slovníku selhalo: DB failure", new RuntimeException("DB failure")));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("UPLOAD_METADATA_SAVE_FAILED"))
                .andExpect(jsonPath("$.message").value(ErrorCode.UPLOAD_METADATA_SAVE_FAILED.getDefaultMessage()));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_duplicate_returnsSpecificStatusCodeAndMessage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyAlreadyExistsException("Slovník se stejným IRI již v Nástroji existuje: http://example.org/test"));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("ONTOLOGY_ALREADY_EXISTS"))
                .andExpect(jsonPath("$.message").value("Slovník se stejným IRI již v Nástroji existuje: http://example.org/test"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testUploadFromFile_unclassifiedUploadFailure_returnsSpecificStatusCodeAndMessage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.ttl", "text/turtle", "x".getBytes());

        when(ontologyUploadService.uploadFromFile(any(), eq("user123"), any(), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyUploadException("Zpracování RDF souboru bylo přerušeno."));

        mockMvc.perform(multipart("/api/ontology/upload").file(file))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("UPLOAD_FAILED"))
                .andExpect(jsonPath("$.message").value(ErrorCode.UPLOAD_FAILED.getDefaultMessage()));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testDeleteOntology_Success() throws Exception {
        Long ontologyId = 1L;

        doNothing().when(ontologyService).deleteOntology(ontologyId);

        mockMvc.perform(delete("/api/ontology/{ontologyId}/delete", ontologyId))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Slovník úspěšně smazán."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testDeleteOntology_NotFound() throws Exception {
        Long ontologyId = 999L;

        doThrow(new com.dia.ismdtoolbackend.exception.OntologyNotFoundException("Slovník s ID 999 nebyl nalezen"))
                .when(ontologyService).deleteOntology(ontologyId);

        mockMvc.perform(delete("/api/ontology/{ontologyId}/delete", ontologyId))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.errorCode").value("ONTOLOGY_NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Slovník s ID 999 nebyl nalezen"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testDeleteOntology_AccessDenied() throws Exception {
        Long ontologyId = 1L;

        ontologySecurity.denyModify();

        mockMvc.perform(delete("/api/ontology/{ontologyId}/delete", ontologyId))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Přístup odepřen: nemáte oprávnění k této operaci."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testDeleteOntology_UnexpectedException() throws Exception {
        Long ontologyId = 1L;

        doThrow(new RuntimeException("Neočekávaná chyba"))
                .when(ontologyService).deleteOntology(ontologyId);

        mockMvc.perform(delete("/api/ontology/{ontologyId}/delete", ontologyId))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Nastala neočekávaná chyba."));
    }

    // ========== Create Ontology Tests ==========

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testCreateOntology_Success() throws Exception {
        String userId = "user123";
        OntologyCreateModel createModel = getOntologyCreateModel();

        OntologySummaryDto expectedMetadata = new OntologySummaryDto();
        expectedMetadata.setGraphName("http://example.org/test-ontology");

        when(ontologyService.createOntology(any(OntologyCreateModel.class), eq(userId)))
                .thenReturn(expectedMetadata);

        mockMvc.perform(post("/api/ontology/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createModel)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.graphName").value("http://example.org/test-ontology"))
                .andExpect(jsonPath("$.message").isString());
    }

    private static OntologyCreateModel getOntologyCreateModel() {
        OntologyCreateModel createModel = new OntologyCreateModel();
        createModel.setNamespace("http://example.org/");
        NameModel nameModel = new NameModel();
        nameModel.setName(java.util.Map.of("cs", "test-ontology"));
        createModel.setNameModel(nameModel);
        DescriptionModel descModel = new DescriptionModel();
        descModel.setDescription(java.util.Map.of("cs", "Test description"));
        createModel.setDescriptionModel(descModel);
        return createModel;
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testCreateOntology_ValidationError() throws Exception {
        String userId = "user123";
        OntologyCreateModel createModel = new OntologyCreateModel();
        NameModel nameModel = new NameModel();
        nameModel.setName(java.util.Map.of("cs", "test-ontology"));
        createModel.setNameModel(nameModel);
        DescriptionModel descModel = new DescriptionModel();
        descModel.setDescription(java.util.Map.of("cs", "Test description"));
        createModel.setDescriptionModel(descModel);

        when(ontologyService.createOntology(any(OntologyCreateModel.class), eq(userId)))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyValidationException("Namespace je povinný"));

        mockMvc.perform(post("/api/ontology/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createModel)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Namespace je povinný"));
    }

    // ========== Edit Ontology Tests ==========

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testEditOntology_Success() throws Exception {
        Long ontologyId = 1L;
        OntologyEditModel editModel = new OntologyEditModel();

        OntologySummaryDto expectedMetadata = new OntologySummaryDto();
        expectedMetadata.setGraphName("http://example.org/test-ontology");

        when(ontologyService.editOntology(eq(ontologyId), any(OntologyEditModel.class)))
                .thenReturn(expectedMetadata);

        mockMvc.perform(patch("/api/ontology/{ontologyId}/edit", ontologyId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(editModel)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.graphName").value("http://example.org/test-ontology"))
                .andExpect(jsonPath("$.message").isString());
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testEditOntology_NotFound() throws Exception {
        Long ontologyId = 999L;
        OntologyEditModel editModel = new OntologyEditModel();

        when(ontologyService.editOntology(eq(ontologyId), any()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyNotFoundException("Slovník nebyl nalezen"));

        mockMvc.perform(patch("/api/ontology/{ontologyId}/edit", ontologyId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(editModel)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("ONTOLOGY_NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Slovník nebyl nalezen"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testEditOntology_RdfDataMissing() throws Exception {
        Long ontologyId = 1L;
        String message = "Slovník https://example.org/s je evidován, ale jeho data v úložišti RDF chybí.";

        when(ontologyService.editOntology(eq(ontologyId), any()))
                .thenThrow(new RdfDataMissingException(message));

        mockMvc.perform(patch("/api/ontology/{ontologyId}/edit", ontologyId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new OntologyEditModel())))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.errorCode").value("RDF_DATA_MISSING"))
                .andExpect(jsonPath("$.message").value(message));
    }

    // ========== Download Ontology Tests ==========

    @Test
    void testDownloadOntology_RdfDataMissing() throws Exception {
        String message = "Slovník https://example.org/s je evidován, ale jeho data v úložišti RDF chybí.";

        when(ontologyDownloadService.downloadOntology(1L, "ttl"))
                .thenThrow(new RdfDataMissingException(message));

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", 1L)
                        .param("format", "ttl"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.errorCode").value("RDF_DATA_MISSING"))
                .andExpect(jsonPath("$.message").value(message));
    }

    @Test
    void testDownloadOntology_TurtleFormat() throws Exception {
        Long ontologyId = 1L;
        String ttlContent = "@prefix owl: <http://www.w3.org/2002/07/owl#> .";

        when(ontologyDownloadService.downloadOntology(ontologyId, "ttl"))
                .thenReturn(ttlContent);

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", ontologyId)
                        .param("format", "ttl"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"ontology_1.ttl\""))
                .andExpect(content().contentType("text/turtle"))
                .andExpect(content().string(ttlContent));
    }

    @Test
    void testDownloadOntology_JsonLdFormat() throws Exception {
        Long ontologyId = 1L;
        String jsonLdContent = "{\"@context\":{},\"@graph\":[]}";

        when(ontologyDownloadService.downloadOntology(ontologyId, "json-ld"))
                .thenReturn(jsonLdContent);

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", ontologyId)
                        .param("format", "json-ld"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"ontology_1.jsonld\""))
                .andExpect(content().contentType("application/ld+json"))
                .andExpect(content().string(jsonLdContent));
    }

    @Test
    void testDownloadOntology_InvalidFormat() throws Exception {
        mockMvc.perform(get("/api/ontology/{ontologyId}/download", 1L)
                        .param("format", "invalid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith(
                        "Nepodporovaný formát: invalid.")));

        verifyNoInteractions(ontologyDownloadService, ontologyService, validationService);
    }

    @Test
    void testDownloadOntology_UppercaseFormat_isNormalised() throws Exception {
        when(validationConfig.isEnableOntologyViolationDownload()).thenReturn(true);
        when(ontologyDownloadService.downloadOntology(1L, "ttl")).thenReturn("ttl body");

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", 1L)
                        .param("format", "TTL"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"ontology_1.ttl\""))
                .andExpect(content().string("ttl body"));
    }

    /**
     * Through the real advice chain: the OFN handler must win over {@code GlobalExceptionHandler}'s catch-all,
     * which would answer 500 INTERNAL_ERROR without the issues.
     */
    @Test
    void testDownloadOntology_ofnNonconformant_returnsTheOfnErrorWithEveryIssue() throws Exception {
        when(validationConfig.isEnableOntologyViolationDownload()).thenReturn(true);
        when(ontologyDownloadService.downloadOntology(1L, "ttl")).thenThrow(new OfnConformanceException(
                OfnConformanceException.Context.DOWNLOAD, "https://x", List.of(new ConformanceIssue(
                        ConformanceIssue.Kind.CONCEPT_INCOMPLETE, "https://x/pojem/a", "pojmy[a]",
                        "pojem není úplný: chybí povinné pole obor-hodnot", null))));

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", 1L)
                        .param("format", "ttl"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("ONTOLOGY_DOWNLOAD_BLOCKED_BY_OFN"))
                .andExpect(jsonPath("$.data.vocabularyIri").value("https://x"))
                .andExpect(jsonPath("$.data.issues[0].conceptIri").value("https://x/pojem/a"))
                .andExpect(jsonPath("$.data.issues[0].kind").value("CONCEPT_INCOMPLETE"));
    }

    @Test
    void testDownloadOntology_MissingFormat_returnsBadRequest() throws Exception {
        mockMvc.perform(get("/api/ontology/{ontologyId}/download", 1L))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));

        verifyNoInteractions(ontologyDownloadService, ontologyService, validationService);
    }

    @Test
    void testDownloadOntology_NotFound() throws Exception {
        Long ontologyId = 999L;

        when(ontologyDownloadService.downloadOntology(ontologyId, "ttl"))
                .thenThrow(new OntologyNotFoundException("Ontology not found"));

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", ontologyId)
                        .param("format", "ttl"))
                .andExpect(status().isNotFound());
    }

    @Test
    void testDownloadOntology_BlockedByValidationErrors_ReturnsErrorDetails() throws Exception {
        Long ontologyId = 21L;
        OntologyRef metadata = new OntologyRef(ontologyId, null, "https://example.com/slovnik", null);

        when(validationConfig.isEnableOntologyViolationDownload()).thenReturn(false);
        when(ontologyService.getOntologyMetadata(ontologyId)).thenReturn(metadata);
        when(validationService.getValidationReport(metadata)).thenReturn(
                new ValidationReportDto(
                        List.of(
                                new ValidationResult(ValidationSeverity.ERROR, "Pojem nemá název", "rule-nazev",
                                        "https://example.com/pojem/1", "http://www.w3.org/2004/02/skos/core#prefLabel", null),
                                new ValidationResult(ValidationSeverity.WARNING, "Doporučujeme popis", "rule-popis",
                                        "https://example.com/pojem/2", null, null)),
                        metadata.graphName(),
                        Instant.now()));

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", ontologyId)
                        .param("format", "json-ld"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("ONTOLOGY_DOWNLOAD_BLOCKED_BY_VALIDATION"))
                .andExpect(jsonPath("$.message").value("Slovník nelze stáhnout, protože obsahuje 1 chybu z kontroly. Opravte je a spusťte kontrolu znovu."))
                .andExpect(jsonPath("$.data.graphName").value("https://example.com/slovnik"))
                .andExpect(jsonPath("$.data.errorCount").value(1))
                .andExpect(jsonPath("$.data.truncated").value(false))
                // only the ERROR is listed; the WARNING does not block and is not reported here
                .andExpect(jsonPath("$.data.errors.length()").value(1))
                .andExpect(jsonPath("$.data.errors[0].ruleName").value("rule-nazev"))
                .andExpect(jsonPath("$.data.errors[0].message").value("Pojem nemá název"))
                .andExpect(jsonPath("$.data.errors[0].focusNodeUri").value("https://example.com/pojem/1"));

        verify(ontologyDownloadService, never()).downloadOntology(anyLong(), anyString());
    }

    @Test
    void testDownloadOntology_BlockedWithManyErrors_TruncatesListButKeepsFullCount() throws Exception {
        Long ontologyId = 21L;
        OntologyRef metadata = new OntologyRef(ontologyId, null, "https://example.com/slovnik", null);

        List<ValidationResult> results = IntStream.range(0, 38)
                .mapToObj(i -> new ValidationResult(ValidationSeverity.ERROR, "Chyba " + i, "rule-" + i,
                        "https://example.com/pojem/" + i, null, null))
                .collect(Collectors.toList());

        when(validationConfig.isEnableOntologyViolationDownload()).thenReturn(false);
        when(ontologyService.getOntologyMetadata(ontologyId)).thenReturn(metadata);
        when(validationService.getValidationReport(metadata)).thenReturn(
                new ValidationReportDto(results, metadata.graphName(), Instant.now()));

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", ontologyId)
                        .param("format", "json-ld"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("ONTOLOGY_DOWNLOAD_BLOCKED_BY_VALIDATION"))
                .andExpect(jsonPath("$.message").value("Slovník nelze stáhnout, protože obsahuje 38 chyb z kontroly. Opravte je a spusťte kontrolu znovu."))
                .andExpect(jsonPath("$.data.errorCount").value(38))
                .andExpect(jsonPath("$.data.truncated").value(true))
                .andExpect(jsonPath("$.data.errors.length()").value(20));
    }

    @Test
    void testDownloadOntology_WarningsOnly_IsNotBlocked() throws Exception {
        Long ontologyId = 1L;
        String ttlContent = "@prefix owl: <http://www.w3.org/2002/07/owl#> .";
        OntologyRef metadata = new OntologyRef(ontologyId, null, "https://example.com/slovnik", null);

        when(validationConfig.isEnableOntologyViolationDownload()).thenReturn(false);
        when(ontologyService.getOntologyMetadata(ontologyId)).thenReturn(metadata);
        when(validationService.getValidationReport(metadata)).thenReturn(
                new ValidationReportDto(
                        List.of(new ValidationResult(ValidationSeverity.WARNING, "Doporučujeme popis", "rule-popis",
                                "https://example.com/pojem/2", null, null)),
                        metadata.graphName(),
                        Instant.now()));
        when(ontologyDownloadService.downloadOntology(ontologyId, "ttl")).thenReturn(ttlContent);

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", ontologyId)
                        .param("format", "ttl"))
                .andExpect(status().isOk())
                .andExpect(content().string(ttlContent));
    }

    @Test
    void testDownloadOntology_ErrorsAllowedByConfig_IsNotBlocked() throws Exception {
        Long ontologyId = 21L;
        String ttlContent = "@prefix owl: <http://www.w3.org/2002/07/owl#> .";

        when(validationConfig.isEnableOntologyViolationDownload()).thenReturn(true);
        when(ontologyDownloadService.downloadOntology(ontologyId, "ttl")).thenReturn(ttlContent);

        mockMvc.perform(get("/api/ontology/{ontologyId}/download", ontologyId)
                        .param("format", "ttl"))
                .andExpect(status().isOk())
                .andExpect(content().string(ttlContent));

        // the report is not even read when downloads with errors are permitted
        verify(validationService, never()).getValidationReport(any());
    }

    // ========== Get Ontology Detail Tests ==========

    @Test
    void testGetOntologyDetail_Success() throws Exception {
        String slug = "test-ontology";
        GetOntologyDto ontologyDto = new GetOntologyDto();
        OntologyDetailMetadataDto metadataModel = new OntologyDetailMetadataDto();
        metadataModel.setSlug(slug);
        metadataModel.setGraphName("http://example.org/test-ontology");

        OntologyDetailModel detailModel = OntologyDetailModel.builder()
                .context("http://example.org/context")
                .iri("http://example.org/test-ontology")
                .types(java.util.List.of())
                .name(java.util.Map.of())
                .description(java.util.Map.of())
                .creationDate("")
                .modificationDate("")
                .concepts(java.util.List.of())
                .build();

        ontologyDto.setOntologyMetadata(metadataModel);
        ontologyDto.setOntologyDetail(detailModel);

        when(ontologyService.getOntologyDetailModel(slug))
                .thenReturn(ontologyDto);

        mockMvc.perform(get("/api/ontology/{slug}/detail", slug))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON));
    }

    @Test
    void testGetOntologyDetail_NotFound() throws Exception {
        String slug = "non-existent-ontology";

        when(ontologyService.getOntologyDetailModel(slug))
                .thenThrow(new OntologyNotFoundException("Ontology not found"));

        mockMvc.perform(get("/api/ontology/{slug}/detail", slug))
                .andExpect(status().isNotFound());
    }

    // ========== Get Validation Report Tests ==========

    @Test
    void testGetValidationReport_Success() throws Exception {
        String slug = "test-ontology";
        OntologyRef metadataModel = new OntologyRef(null, slug, "http://example.org/test-ontology", null);

        java.time.Instant timestamp = java.time.Instant.parse("2026-08-24T10:15:30Z");
        com.dia.ismdtoolbackend.client.validation.ValidationResult result = new com.dia.ismdtoolbackend.client.validation.ValidationResult(
                com.dia.ismdtoolbackend.client.validation.ValidationSeverity.ERROR,
                "Chybí název pojmu",
                "rule-name-required",
                "http://example.org/test-ontology/pojem/1",
                "http://www.w3.org/2004/02/skos/core#prefLabel",
                null);

        when(ontologyService.getOntologyMetadataBySlug(slug)).thenReturn(metadataModel);
        when(validationService.getValidationReportOrEmpty(metadataModel)).thenReturn(
                new com.dia.ismdtoolbackend.client.validation.ValidationReportDto(List.of(result), metadataModel.graphName(), timestamp));

        mockMvc.perform(get("/api/ontology/{slug}/validation-report", slug))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.results.length()").value(1))
                .andExpect(jsonPath("$.data.results[0].severity").value("ERROR"))
                .andExpect(jsonPath("$.data.results[0].message").value("Chybí název pojmu"))
                .andExpect(jsonPath("$.data.ontologyIri").value("http://example.org/test-ontology"))
                .andExpect(jsonPath("$.data.timestamp").exists());
    }

    /** Never validated is a state, not an error — an empty report, not a 404. */
    @Test
    void testGetValidationReport_NeverValidatedReturnsEmptyReport() throws Exception {
        String slug = "test-ontology";
        OntologyRef metadataModel = new OntologyRef(null, slug, "http://example.org/test-ontology", null);

        when(ontologyService.getOntologyMetadataBySlug(slug)).thenReturn(metadataModel);
        when(validationService.getValidationReportOrEmpty(metadataModel)).thenReturn(
                new com.dia.ismdtoolbackend.client.validation.ValidationReportDto(List.of(), metadataModel.graphName(), null));

        mockMvc.perform(get("/api/ontology/{slug}/validation-report", slug))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results.length()").value(0))
                .andExpect(jsonPath("$.data.ontologyIri").value("http://example.org/test-ontology"))
                .andExpect(jsonPath("$.data.timestamp").doesNotExist());
    }

    /** The report is keyed off the ontology, so an unknown slug 404s before the report lookup. */
    @Test
    void testGetValidationReport_OntologyNotFound() throws Exception {
        String slug = "non-existent-ontology";

        when(ontologyService.getOntologyMetadataBySlug(slug))
                .thenThrow(new OntologyNotFoundException("Ontology not found"));

        mockMvc.perform(get("/api/ontology/{slug}/validation-report", slug))
                .andExpect(status().isNotFound());

        verify(validationService, never()).getValidationReportOrEmpty(any());
    }

    /**
     * The tool's own ValidationException has its own handler — it must surface its message, not
     * fall through to the generic catch-all's masked "Nastala neočekávaná chyba."
     */
    @Test
    void testGetValidationReport_ReportLookupFailureIsHandled() throws Exception {
        String slug = "test-ontology";
        OntologyRef metadataModel = new OntologyRef(null, slug, "http://example.org/test-ontology", null);

        when(ontologyService.getOntologyMetadataBySlug(slug)).thenReturn(metadataModel);
        when(validationService.getValidationReportOrEmpty(metadataModel))
                .thenThrow(new com.dia.ismdtoolbackend.exception.ValidationException(
                        "Během načítání zprávy z kontroly došlo k chybě", new RuntimeException("DB down")));

        mockMvc.perform(get("/api/ontology/{slug}/validation-report", slug))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value(ErrorCode.VALIDATION_REPORT_FAILED.getDefaultMessage()));
    }

    // ========== Get Ontology List Tests ==========

    @Test
    void testGetOntologyList_AllOntologies() throws Exception {
        OntologySummaryDto ontology1 = new OntologySummaryDto();
        ontology1.setId(1L);
        ontology1.setGraphName("http://example.org/ontology1");
        ontology1.setSlug("ontology-1");
        ontology1.setConceptCount(7);

        OntologySummaryDto ontology2 = new OntologySummaryDto();
        ontology2.setId(2L);
        ontology2.setGraphName("http://example.org/ontology2");
        ontology2.setSlug("ontology-2");

        when(ontologyService.list(eq(new OntologyListQuery(null, null, null, null, null, null)), eq(new PageParams(20, 0))))
                .thenReturn(new PageDto<>(List.of(ontology1, ontology2), 2, 20, 0));

        mockMvc.perform(get("/api/ontology/list"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.totalCount").value(2))
                .andExpect(jsonPath("$.data.limit").value(20))
                .andExpect(jsonPath("$.data.offset").value(0))
                .andExpect(jsonPath("$.data.items[0].id").value(1))
                .andExpect(jsonPath("$.data.items[0].graphName").value("http://example.org/ontology1"))
                .andExpect(jsonPath("$.data.items[0].conceptCount").value(7))
                // The public list names no owner and carries no comments.
                .andExpect(jsonPath("$.data.items[0].user").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].comments").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].id").value(2))
                .andExpect(jsonPath("$.data.items[1].graphName").value("http://example.org/ontology2"))
                .andExpect(jsonPath("$.message").value("Žádost o seznam slovníků proběhla úspěšně."));
    }

    @Test
    void testGetOntologyList_ByUserId() throws Exception {
        String userId = "user123";
        OntologySummaryDto ontology1 = new OntologySummaryDto();
        ontology1.setId(1L);
        ontology1.setGraphName("http://example.org/ontology1");

        when(ontologyService.list(eq(new OntologyListQuery(userId, null, null, null, null, null)), eq(new PageParams(20, 0))))
                .thenReturn(new PageDto<>(List.of(ontology1), 1, 20, 0));

        mockMvc.perform(get("/api/ontology/list")
                        .param("userId", userId))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(1))
                .andExpect(jsonPath("$.data.items[0].user").doesNotExist())
                .andExpect(jsonPath("$.message").value("Žádost o seznam slovníků proběhla úspěšně."));
    }

    @Test
    void testGetOntologyList_ByPublishedStatus() throws Exception {
        OntologySummaryDto ontology1 = new OntologySummaryDto();
        ontology1.setId(1L);
        ontology1.setGraphName("http://example.org/ontology1");
        ontology1.setIsPublished(true);

        when(ontologyService.list(eq(new OntologyListQuery(null, true, null, null, null, null)), eq(new PageParams(20, 0))))
                .thenReturn(new PageDto<>(List.of(ontology1), 1, 20, 0));

        mockMvc.perform(get("/api/ontology/list")
                        .param("isPublished", "true"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].isPublished").value(true))
                .andExpect(jsonPath("$.message").value("Žádost o seznam slovníků proběhla úspěšně."));
    }

    @Test
    void testGetOntologyList_BySlugs() throws Exception {
        OntologySummaryDto ontology1 = new OntologySummaryDto();
        ontology1.setId(1L);
        ontology1.setSlug("ontology-1");
        ontology1.setGraphName("http://example.org/ontology1");

        OntologySummaryDto ontology2 = new OntologySummaryDto();
        ontology2.setId(2L);
        ontology2.setSlug("ontology-2");
        ontology2.setGraphName("http://example.org/ontology2");

        when(ontologyService.list(
                eq(new OntologyListQuery(null, null, List.of("ontology-1", "ontology-2"), null, null, null)),
                eq(new PageParams(20, 0))))
                .thenReturn(new PageDto<>(List.of(ontology1, ontology2), 2, 20, 0));

        mockMvc.perform(get("/api/ontology/list")
                        .param("slugs", "ontology-1", "ontology-2"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.items[0].slug").value("ontology-1"))
                .andExpect(jsonPath("$.data.items[1].slug").value("ontology-2"))
                .andExpect(jsonPath("$.message").value("Žádost o seznam slovníků proběhla úspěšně."));
    }

    @Test
    void testGetOntologyList_EmptyResult() throws Exception {
        when(ontologyService.list(eq(new OntologyListQuery(null, null, null, null, null, null)), eq(new PageParams(20, 0))))
                .thenReturn(new PageDto<>(List.of(), 0, 20, 0));

        mockMvc.perform(get("/api/ontology/list"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items.length()").value(0))
                .andExpect(jsonPath("$.message").value("Žádost o seznam slovníků proběhla úspěšně."));
    }

    @Test
    void testGetOntologyList_CombinedFilters() throws Exception {
        String userId = "user123";
        OntologySummaryDto ontology1 = new OntologySummaryDto();
        ontology1.setId(1L);
        ontology1.setGraphName("http://example.org/ontology1");
        ontology1.setIsPublished(true);

        when(ontologyService.list(eq(new OntologyListQuery(userId, true, null, null, null, null)), eq(new PageParams(20, 0))))
                .thenReturn(new PageDto<>(List.of(ontology1), 1, 20, 0));

        mockMvc.perform(get("/api/ontology/list")
                        .param("userId", userId)
                        .param("isPublished", "true"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].user").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].isPublished").value(true))
                .andExpect(jsonPath("$.message").value("Žádost o seznam slovníků proběhla úspěšně."));
    }

    @Test
    void testGetOntologyList_forwardsEveryFilterAndThePage() throws Exception {
        when(ontologyService.list(any(), any())).thenReturn(new PageDto<>(List.of(), 41, 10, 30));

        mockMvc.perform(get("/api/ontology/list")
                        .param("userId", "user123")
                        .param("graphName", "http://example.org/ontology1")
                        .param("q", "slovník")
                        .param("sort", "UPDATED")
                        .param("limit", "10")
                        .param("offset", "30"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(41))
                .andExpect(jsonPath("$.data.limit").value(10))
                .andExpect(jsonPath("$.data.offset").value(30));

        verify(ontologyService).list(
                new OntologyListQuery("user123", null, List.of(), "http://example.org/ontology1", "slovník",
                        OntologyListSort.UPDATED),
                new PageParams(10, 30));
    }

    @ParameterizedTest
    @CsvSource({"limit,0", "limit,101", "offset,-1"})
    void testGetOntologyList_outOfRangePage_isBadRequest(String param, String value) throws Exception {
        mockMvc.perform(get("/api/ontology/list").param(param, value))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_ARGUMENT"));
        verifyNoInteractions(ontologyService);
    }

    @Test
    void testGetOntologyList_unknownSort_isBadRequest() throws Exception {
        mockMvc.perform(get("/api/ontology/list").param("sort", "SIZE"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_PARAMETER"));
        verifyNoInteractions(ontologyService);
    }

    // ========== Validate Ontology Tests ==========

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testValidateOntology_Success() throws Exception {
        String slug = "test-ontology";
        String userId = "user123";

        OntologyRef ontologyMetadata = new OntologyRef(1L, slug, "http://example.org/test-ontology", null);

        com.dia.ismdtoolbackend.client.validation.ValidationReportDto validationReport = new com.dia.ismdtoolbackend.client.validation.ValidationReportDto();

        when(ontologyService.getOntologyMetadataBySlug(slug)).thenReturn(ontologyMetadata);
        when(ontologyService.getTtlContentFromOntology(any()))
                .thenReturn("@prefix owl: <http://www.w3.org/2002/07/owl#> .");
        when(validationClient.requestValidation(anyString(), anyString()))
                .thenReturn(java.util.Optional.of(validationReport));
        doNothing().when(validationService).saveValidationReport(any(), any(), eq(userId));

        mockMvc.perform(post("/api/ontology/{slug}/validate", slug))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").exists())
                .andExpect(jsonPath("$.message").value("Validace proběhla úspěšně."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testValidateOntology_ValidationFailed() throws Exception {
        String slug = "test-ontology";

        OntologyRef ontologyMetadata = new OntologyRef(1L, slug, "http://example.org/test-ontology", null);

        com.dia.ismdtoolbackend.client.validation.ValidationReportDto validationReport = new com.dia.ismdtoolbackend.client.validation.ValidationReportDto();

        when(ontologyService.getOntologyMetadataBySlug(slug)).thenReturn(ontologyMetadata);
        when(ontologyService.getTtlContentFromOntology(any()))
                .thenReturn("@prefix owl: <http://www.w3.org/2002/07/owl#> .");
        when(validationClient.requestValidation(anyString(), anyString()))
                .thenReturn(java.util.Optional.of(validationReport));

        mockMvc.perform(post("/api/ontology/{slug}/validate", slug))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").exists())
                .andExpect(jsonPath("$.message").value("Validace proběhla úspěšně."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testValidateOntology_ServiceUnavailable_returns503() throws Exception {
        String slug = "test-ontology";

        OntologyRef ontologyMetadata = new OntologyRef(1L, slug, "http://example.org/test-ontology", null);

        when(ontologyService.getOntologyMetadataBySlug(slug)).thenReturn(ontologyMetadata);
        when(ontologyService.getTtlContentFromOntology(any()))
                .thenReturn("@prefix owl: <http://www.w3.org/2002/07/owl#> .");
        // Validator down → client throws the unavailable exception → 503.
        when(validationClient.requestValidation(anyString(), anyString()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.ValidationServiceUnavailableException(
                        "Validační služba", "validator unreachable"));

        mockMvc.perform(post("/api/ontology/{slug}/validate", slug))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Validační služba není momentálně dostupná."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testValidateOntology_ValidatorRejectedInput_returns400WithValidatorMessage() throws Exception {
        String slug = "test-ontology";

        OntologyRef ontologyMetadata = new OntologyRef(1L, slug, "http://example.org/test-ontology", null);

        when(ontologyService.getOntologyMetadataBySlug(slug)).thenReturn(ontologyMetadata);
        when(ontologyService.getTtlContentFromOntology(any()))
                .thenReturn("bad ttl");
        // Validator answered with a 4xx → client throws a rejection carrying the validator's message → 400.
        when(validationClient.requestValidation(anyString(), anyString()))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyValidationException(
                        "Invalid TTL syntax: line 3"));

        mockMvc.perform(post("/api/ontology/{slug}/validate", slug))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Invalid TTL syntax: line 3"));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testValidateOntology_AccessDenied() throws Exception {
        String slug = "test-ontology";

        ontologySecurity.denyModify();

        mockMvc.perform(post("/api/ontology/{slug}/validate", slug))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Přístup odepřen: nemáte oprávnění k této operaci."));
    }

    /** The target comes from the path slug; a body naming another ontology is ignored. */
    @Test
    @WithMockSecurityUser(userId = "user123")
    void testValidateOntology_bodyCannotRedirectTarget() throws Exception {
        OntologyRef owned = new OntologyRef(1L, "test-ontology", "http://example.org/test-ontology", null);
        when(ontologyService.getOntologyMetadataBySlug("test-ontology")).thenReturn(owned);
        when(ontologyService.getTtlContentFromOntology(owned)).thenReturn("ttl");
        when(validationClient.requestValidation("ttl", "http://example.org/test-ontology"))
                .thenReturn(java.util.Optional.of(new com.dia.ismdtoolbackend.client.validation.ValidationReportDto()));

        mockMvc.perform(post("/api/ontology/{slug}/validate", "test-ontology")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":2,\"graphName\":\"http://example.org/other-users-ontology\"}"))
                .andExpect(status().isOk());

        verify(ontologyService).getTtlContentFromOntology(owned);
        verify(validationService).saveValidationReport(any(), eq(owned), eq("user123"));
    }

    // ========== Get Concepts By IRI Tests ==========

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testGetConceptsByIri_IsmdSuccess_includesSlug() throws Exception {
        String iri = "http://example.org/test-ontology";

        MinimalConceptDto concept = MinimalConceptDto.builder()
                .iri(iri + "/pojem/foo")
                .slug("foo")
                .name(java.util.Map.of("cs", "Foo"))
                .conceptType(com.dia.ismdtoolbackend.enums.ConceptType.TRIDA)
                .build();

        when(ontologyService.getConceptsByIri(iri, SearchSource.ISMD))
                .thenReturn(java.util.List.of(concept));

        mockMvc.perform(get("/api/ontology/concepts")
                        .param("iri", iri)
                        .param("source", "ISMD"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].iri").value(iri + "/pojem/foo"))
                .andExpect(jsonPath("$.data[0].slug").value("foo"))
                .andExpect(jsonPath("$.data[0].name.cs").value("Foo"))
                .andExpect(jsonPath("$.data[0].conceptType").value("TRIDA"))
                .andExpect(jsonPath("$.message").value("Seznam pojmů byl úspěšně načten."));
    }

    /** ISMD vocabularies are drafts or working copies; an anonymous caller gets NKD only. */
    @Test
    void testGetConceptsByIri_IsmdAnonymous_401WithoutServiceCall() throws Exception {
        mockMvc.perform(get("/api/ontology/concepts")
                        .param("iri", "http://example.org/test-ontology")
                        .param("source", "ISMD"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.errorCode").value("UNAUTHORIZED"));

        verify(ontologyService, never()).getConceptsByIri(any(), any());
    }

    @Test
    void testGetConceptsByIri_NkdSuccess_omitsSlug() throws Exception {
        String iri = "https://data.gov.cz/zdroj/slovnik/test";

        MinimalConceptDto concept = MinimalConceptDto.builder()
                .iri(iri + "/pojem/bar")
                .name(java.util.Map.of("cs", "Bar"))
                .conceptType(com.dia.ismdtoolbackend.enums.ConceptType.VZTAH)
                .build();

        when(ontologyService.getConceptsByIri(iri, SearchSource.NKD))
                .thenReturn(java.util.List.of(concept));

        mockMvc.perform(get("/api/ontology/concepts")
                        .param("iri", iri)
                        .param("source", "NKD"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].iri").value(iri + "/pojem/bar"))
                .andExpect(jsonPath("$.data[0].name.cs").value("Bar"))
                .andExpect(jsonPath("$.data[0].conceptType").value("VZTAH"))
                // FE uses IRI for NKD navigation — slug must be omitted (NON_NULL).
                .andExpect(jsonPath("$.data[0].slug").doesNotExist())
                .andExpect(jsonPath("$.message").value("Seznam pojmů byl úspěšně načten."));
    }

    @Test
    void testGetConceptsByIri_EmptyListCoercedToEmptyArray() throws Exception {
        String iri = "https://data.gov.cz/zdroj/slovnik/test";

        when(ontologyService.getConceptsByIri(iri, SearchSource.NKD))
                .thenReturn(java.util.List.of());

        mockMvc.perform(get("/api/ontology/concepts")
                        .param("iri", iri)
                        .param("source", "NKD"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testGetConceptsByIri_ServiceNotFoundRelayed() throws Exception {
        String iri = "http://example.org/missing";

        when(ontologyService.getConceptsByIri(iri, SearchSource.ISMD))
                .thenThrow(new com.dia.ismdtoolbackend.exception.OntologyNotFoundException(
                        "Slovník s IRI " + iri + " nebyl nalezen."));

        mockMvc.perform(get("/api/ontology/concepts")
                        .param("iri", iri)
                        .param("source", "ISMD"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Slovník s IRI " + iri + " nebyl nalezen."));
    }

    @Test
    void testGetConceptsByIri_NkdNotFoundRelayed() throws Exception {
        String iri = "https://data.gov.cz/zdroj/slovnik/missing";

        when(ontologyService.getConceptsByIri(iri, SearchSource.NKD))
                .thenThrow(new NkdResourceNotFoundException(
                        "Slovník s IRI " + iri + " nebyl v NKD nalezen."));

        mockMvc.perform(get("/api/ontology/concepts")
                        .param("iri", iri)
                        .param("source", "NKD"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("Slovník s IRI " + iri + " nebyl v NKD nalezen."));
    }

    @Test
    @WithMockSecurityUser(userId = "user123")
    void testGetConceptsByIri_UnsupportedSourceRelayed() throws Exception {
        String iri = "http://example.org/x";

        when(ontologyService.getConceptsByIri(iri, SearchSource.UNPUBLISHED))
                .thenThrow(new IllegalArgumentException(
                        "Nepodporovaný zdroj: UNPUBLISHED. Povolené hodnoty: ISMD, NKD."));

        mockMvc.perform(get("/api/ontology/concepts")
                        .param("iri", iri)
                        .param("source", "UNPUBLISHED"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void testGetConceptsByIri_UnknownSourceRejected() throws Exception {
        mockMvc.perform(get("/api/ontology/concepts")
                        .param("iri", "http://example.org/x")
                        .param("source", "BOGUS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void testGetConceptsByIri_MissingSourceParamRejected() throws Exception {
        mockMvc.perform(get("/api/ontology/concepts")
                        .param("iri", "http://example.org/x"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void testGetConceptsByIri_MissingIriParamRejected() throws Exception {
        mockMvc.perform(get("/api/ontology/concepts")
                        .param("source", "ISMD"))
                .andExpect(status().isBadRequest());
    }

    // ========== Validate: no report ==========

    /** An empty answer from the validator is an outage: 503, and nothing is saved. */
    @Test
    @WithMockSecurityUser(userId = "user123")
    void testValidateOntology_NoReportReceived_returns503AndSavesNothing() throws Exception {
        OntologyRef ontologyMetadata = new OntologyRef(null, null, "http://example.org/test-ontology", null);
        when(ontologyService.getOntologyMetadataBySlug("test-ontology")).thenReturn(ontologyMetadata);
        when(ontologyService.getTtlContentFromOntology(any())).thenReturn("ttl");
        when(validationClient.requestValidation("ttl", "http://example.org/test-ontology"))
                .thenReturn(java.util.Optional.empty());

        mockMvc.perform(post("/api/ontology/{slug}/validate", "test-ontology"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("Validační služba není momentálně dostupná."));

        verify(validationClient).requestValidation("ttl", "http://example.org/test-ontology");
        verifyNoInteractions(validationService);
    }

    // ========== List: empty slug list ==========

    /** An empty {@code slugs} parameter is no filter: the plain list is served. */
    @Test
    void testGetOntologyList_EmptySlugs_isNoFilter() throws Exception {
        when(ontologyService.list(any(), any())).thenReturn(new PageDto<>(List.of(), 0, 20, 0));

        mockMvc.perform(get("/api/ontology/list").param("slugs", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0));

        verify(ontologyService).list(new OntologyListQuery(null, null, List.of(), null, null, null),
                new PageParams(20, 0));
    }

    // ========== Resolve concept references ==========

    private static final String RESOLVE_URL = "/api/ontology/concepts/resolve";

    /** Datatype namespaces, CURIEs and non-http schemes are dropped before resolution; order is kept. */
    @Test
    void resolveConcepts_dropsDatatypeAndNonHttpIris_beforeResolving() throws Exception {
        String httpIri = "http://example.org/pojem/a";
        String httpsIri = "https://example.org/pojem/b";
        ResolvedConceptDto resolvedA = ResolvedConceptDto.builder()
                .iri(httpIri)
                .conceptName(java.util.Map.of("cs", "Pojem A"))
                .conceptSlug("pojem-a")
                .ontologyIri("http://example.org/slovnik")
                .source(SearchSource.ISMD)
                .build();
        when(referencedConceptResolutionEngine.resolveAllForDisplay(List.of(httpIri, httpsIri)))
                .thenReturn(java.util.Map.of(httpIri, resolvedA));

        mockMvc.perform(post(RESOLVE_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"iris":[
                                  "http://example.org/pojem/a",
                                  "http://www.w3.org/2001/XMLSchema#string",
                                  "http://www.w3.org/2000/01/rdf-schema#Literal",
                                  "xsd:date",
                                  "urn:uuid:1234",
                                  "ftp://example.org/x",
                                  "https://example.org/pojem/b"
                                ]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Metadata referencovaných pojmů byla úspěšně načtena."))
                .andExpect(jsonPath("$.data.resolved.length()").value(1))
                .andExpect(jsonPath("$.data.resolved['http://example.org/pojem/a'].conceptSlug").value("pojem-a"))
                .andExpect(jsonPath("$.data.resolved['http://example.org/pojem/a'].source").value("ISMD"))
                .andExpect(jsonPath("$.data.resolved['http://example.org/pojem/a'].conceptName.cs").value("Pojem A"))
                // NON_NULL: unresolved relationship ends are omitted, not null
                .andExpect(jsonPath("$.data.resolved['http://example.org/pojem/a'].resolvedRange").doesNotExist());

        verify(referencedConceptResolutionEngine).resolveAllForDisplay(List.of(httpIri, httpsIri));
        verifyNoMoreInteractions(referencedConceptResolutionEngine);
    }

    /** Only datatypes in the batch: the engine is asked for nothing and the map is empty, not an error. */
    @Test
    void resolveConcepts_onlyDatatypes_resolvesEmptyList() throws Exception {
        when(referencedConceptResolutionEngine.resolveAllForDisplay(List.of())).thenReturn(java.util.Map.of());

        mockMvc.perform(post(RESOLVE_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"iris\":[\"http://www.w3.org/2001/XMLSchema#integer\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resolved").isMap())
                .andExpect(jsonPath("$.data.resolved.length()").value(0));

        verify(referencedConceptResolutionEngine).resolveAllForDisplay(List.of());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"{\"iris\":[]}", "{}", "{\"iris\":[\" \"]}"})
    void resolveConcepts_emptyOrBlankIris_returns400WithoutResolving(String body) throws Exception {
        mockMvc.perform(post(RESOLVE_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("REQUEST_VALIDATION_FAILED"));

        verifyNoInteractions(referencedConceptResolutionEngine);
    }

    @Test
    void resolveConcepts_batchAtTheCap_isAccepted_andOneOver_returns400() throws Exception {
        when(referencedConceptResolutionEngine.resolveAllForDisplay(org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(java.util.Map.of());

        mockMvc.perform(post(RESOLVE_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(irisBody(ResolveConceptsRequest.MAX_IRIS)))
                .andExpect(status().isOk());

        mockMvc.perform(post(RESOLVE_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(irisBody(ResolveConceptsRequest.MAX_IRIS + 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("REQUEST_VALIDATION_FAILED"));
    }

    private static String irisBody(int count) {
        return java.util.stream.IntStream.range(0, count)
                .mapToObj(i -> "\"https://x/pojem/p" + i + "\"")
                .collect(java.util.stream.Collectors.joining(",", "{\"iris\":[", "]}"));
    }
}
