package com.dia.ismdtoolbackend.controller;

import com.dia.ismdtoolbackend.utility.paging.PageParams;
import com.dia.ismdtoolbackend.models.OntologyListSort;
import com.dia.ismdtoolbackend.models.OntologyListQuery;
import com.dia.ismdtoolbackend.controller.dto.PageDto;
import com.dia.ismdtoolbackend.models.OntologyRef;
import com.dia.ismdtoolbackend.controller.dto.OntologySummaryDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyUploadResultDto;
import com.dia.ismdtoolbackend.config.security.SecurityUser;
import com.dia.ismdtoolbackend.client.ValidationClient;
import com.dia.ismdtoolbackend.config.ValidationConfig;
import com.dia.ismdtoolbackend.controller.dto.ApiResponseDto;
import com.dia.ismdtoolbackend.controller.dto.GetOntologyDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsRequestDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyCreateWithConceptsResponseDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyIriCheckRequestDto;
import com.dia.ismdtoolbackend.controller.dto.OntologyIriCheckResponseDto;
import com.dia.ismdtoolbackend.controller.dto.MinimalConceptDto;
import com.dia.ismdtoolbackend.controller.dto.ResolveConceptsRequest;
import com.dia.ismdtoolbackend.controller.dto.ResolveConceptsResponse;
import com.dia.ismdtoolbackend.controller.dto.ResolvedConceptDto;
import com.dia.ismdtoolbackend.controller.dto.ValidationErrorSummaryDto;
import com.dia.ismdtoolbackend.enums.NormalizeMode;
import com.dia.ismdtoolbackend.enums.SearchSource;
import com.dia.ismdtoolbackend.exception.OntologyDownloadBlockedException;
import com.dia.ismdtoolbackend.exception.ValidationServiceUnavailableException;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.service.OntologyDownloadService;
import com.dia.ismdtoolbackend.service.OntologyService;
import com.dia.ismdtoolbackend.service.OntologyUploadService;
import com.dia.ismdtoolbackend.service.ValidationService;
import com.dia.ismdtoolbackend.service.impl.ReferencedConceptResolutionEngine;
import com.dia.ismdtoolbackend.service.snapshot.NkdSnapshotWarmer;
import com.dia.ismdtoolbackend.client.validation.ValidationReport;
import com.dia.ismdtoolbackend.client.validation.ValidationReportDto;
import com.dia.ismdtoolbackend.client.validation.ValidationResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@RestController
@RequestMapping("/api/ontology")
@RequiredArgsConstructor
@Slf4j
public class OntologyController {

    private static final Set<String> SUPPORTED_DOWNLOAD_FORMATS = Set.of("ttl", "json-ld");

    /** Datatype namespaces; a range pointing here is a datatype, never a concept. */
    private static final String XSD_NAMESPACE = "http://www.w3.org/2001/XMLSchema#";
    private static final String RDFS_NAMESPACE = "http://www.w3.org/2000/01/rdf-schema#";

    private final OntologyService ontologyService;
    private final OntologyUploadService ontologyUploadService;
    private final OntologyDownloadService ontologyDownloadService;
    private final ValidationService validationService;
    private final ValidationClient validationClient;
    private final ValidationConfig validationConfig;
    private final NkdSnapshotWarmer nkdSnapshotWarmer;
    private final ReferencedConceptResolutionEngine referencedConceptResolutionEngine;

    @Operation(
            summary = "Nahrání slovníku ze souboru",
            description = "Umožňuje nahrát a importovat slovník ze souboru Turtle, JSON-LD, Excel (.xlsx), Archi (.xml) nebo Enterprise Architect (.xml, .xmi). Excel, Archi a EA soubor nejprve převede validační služba na slovník dle OFN Slovníky. Slovník je uložen do RDF úložiště a poté validován. Vyžaduje autentizaci."
    )
    @PostMapping(path="/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponseDto<OntologyUploadResultDto>> uploadFromFile(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "normalizeMode", required = false) NormalizeMode normalizeMode,
            @RequestParam(value = "conceptsToNormalize", required = false) List<String> conceptsToNormalize,
            @AuthenticationPrincipal SecurityUser securityUser) throws IOException {

        log.info(
                "Ontology upload requested, fileName: {}, normalizeMode: {}, userId: {}",
                file.getOriginalFilename(),
                normalizeMode,
                securityUser.getUserId()
        );

        OntologyUploadResultDto uploaded = ontologyUploadService.uploadFromFile(
                file, securityUser.getUserId(), normalizeMode, conceptsToNormalize);
        String graphName = uploaded.ontology().getGraphName();
        log.info("Ontology upload successful: {}", graphName);

        // Post-commit, NKD-independent: warm NKD local-copy snapshots for any published-concept links
        // off the request thread. If NKD is down the graph stays cold and first detail-view heals it.
        // Guarded: a saturated executor (TaskRejectedException) must never fail an already-committed upload.
        // warmGraphNow, not warmGraph: the graph just changed, so the read-path scan throttle must not
        // suppress this scan.
        try {
            nkdSnapshotWarmer.warmGraphNow(graphName);
        } catch (Exception e) {
            log.warn("Could not trigger NKD snapshot warming for uploaded graph {}: {}",
                    graphName, e.getMessage());
        }

        return ResponseEntity.ok().body(ApiResponseDto.success(uploaded, uploadMessage(uploaded)));
    }

    /** Names what the import left out or corrected, so a partial import does not read as a full one. */
    static String uploadMessage(OntologyUploadResultDto uploaded) {
        StringBuilder message = new StringBuilder("Slovník úspěšně nahrán: ").append(uploaded.ontology().getGraphName());
        int rejected = uploaded.rejectedConcepts().size();
        if (rejected > 0) {
            message.append(". Neimportované pojmy: ").append(rejected);
            long kept = uploaded.rejectedConcepts().stream().filter(r -> !r.referencedBy().isEmpty()).count();
            if (kept > 0) {
                message.append(" (z toho ponechány jako odkaz z jiných pojmů: ").append(kept).append(")");
            }
        }
        int corrected = uploaded.correctedIris().size();
        if (corrected > 0) {
            message.append(". IRI opravená o koncové lomítko: ").append(corrected);
        }
        return message.toString();
    }

    @Operation(
            summary = "Smazání slovníku",
            description = "Smaže slovník a všechna jeho data z RDF úložiště i databáze. Vyžaduje oprávnění vlastníka nebo administrátora."
    )
    @DeleteMapping("/{ontologyId}/delete")
    @PreAuthorize("@ontologySecurityService.canModify(#ontologyId)")
    public ResponseEntity<ApiResponseDto<Void>> deleteOntology(
            @PathVariable Long ontologyId,
            @AuthenticationPrincipal SecurityUser securityUser) {

        log.info(
                "Ontology delete requested, ontologyId: {}, userId: {}, isAdmin: {}",
                ontologyId,
                securityUser.getUserId(),
                securityUser.isAdmin()
        );

        ontologyService.deleteOntology(ontologyId);
        return ResponseEntity.ok(ApiResponseDto.success("Slovník úspěšně smazán."));
    }

    @Operation(
            summary = "Ověření IRI nového slovníku",
            description = "Sestaví IRI z názvu a namespace stejným způsobem jako vytvoření slovníku. "
                    + "Vrací valid a available; dostupnost ověřuje pouze v lokální databázi. "
                    + "Neplatné IRI má oba příznaky false. Nic neukládá ani nerezervuje. Vyžaduje autentizaci."
    )
    @PostMapping("/check-iri")
    public ResponseEntity<ApiResponseDto<OntologyIriCheckResponseDto>> checkIri(
            @Valid @RequestBody OntologyIriCheckRequestDto request) {
        return ResponseEntity.ok(ApiResponseDto.success(ontologyService.checkIri(request), "Kontrola IRI dokončena."));
    }

    @Operation(
            summary = "Vytvoření nového slovníku",
            description = "Vytvoří nový prázdný slovník s definovaným jmenným prostorem, názvem a popisem. Slovník je uložen do RDF úložiště. Vyžaduje autentizaci."
    )
    @PostMapping("/create")
    public ResponseEntity<ApiResponseDto<OntologySummaryDto>> createOntology(
            @Valid @RequestBody OntologyCreateModel ontologyCreateModel,
            @AuthenticationPrincipal SecurityUser securityUser) {


        log.info("Ontology create requested, namespace: {}, userId: {}",
                ontologyCreateModel.getNamespace(), securityUser.getUserId());

        OntologySummaryDto createdOntology = ontologyService.createOntology(ontologyCreateModel, securityUser.getUserId());
        log.info("Ontology create successful, ontologyId: {}, slug: {}", createdOntology.getId(), createdOntology.getSlug());

        return ResponseEntity.ok().body(ApiResponseDto.success(createdOntology, "Slovník úspěšně vytvořen: " + createdOntology.getGraphName()));
    }

    @Operation(
            summary = "Vytvoření slovníku s vybranými pojmy",
            description = "Přijme nový slovník a vybrané pojmy. Sestaví finální IRI a převede refs na vazby. "
                    + "Používá stejné validace a RDF tvorbu jako běžné vytvoření. "
                    + "Obsazené IRI slovníku vrací 409. Nic nepřidává do existujícího slovníku. Vyžaduje autentizaci."
    )
    @PostMapping("/create-with-concepts")
    public ResponseEntity<ApiResponseDto<OntologyCreateWithConceptsResponseDto>> createWithConcepts(
            @Valid @RequestBody OntologyCreateWithConceptsRequestDto request,
            @AuthenticationPrincipal SecurityUser securityUser) {
        return ResponseEntity.status(201).body(ApiResponseDto.success(
                ontologyService.createWithConcepts(request, securityUser.getUserId()), "Slovník a pojmy byly vytvořeny."));
    }

    @Operation(
            summary = "Úprava slovníku",
            description = "Umožňuje upravit metadata slovníku (název, popis) v různých jazycích. Vyžaduje oprávnění vlastníka nebo administrátora."
    )
    @PatchMapping("/{ontologyId}/edit")
    @PreAuthorize("@ontologySecurityService.canModify(#ontologyId)")
    public ResponseEntity<ApiResponseDto<OntologySummaryDto>> editOntology(
            @RequestBody OntologyEditModel ontologyEditModel,
            @AuthenticationPrincipal SecurityUser securityUser,
            @PathVariable Long ontologyId
    ) {
        log.info(
                "Ontology edit requested, ontologyId: {}, userId: {}, isAdmin: {}",
                ontologyId,
                securityUser.getUserId(),
                securityUser.isAdmin()
        );


        OntologySummaryDto updatedOntology = ontologyService.editOntology(ontologyId, ontologyEditModel);
        log.info("Ontology edit successful, ontologyId: {}, slug: {}", updatedOntology.getId(), updatedOntology.getSlug());

        return ResponseEntity.ok().body(ApiResponseDto.success(updatedOntology, "Slovník úspěšně upraven: " + updatedOntology.getGraphName()));
    }

    @Operation(
            summary = "Stažení slovníku",
            description = "Umožňuje stáhnout slovník v požadovaném formátu (TTL, JSON-LD). Pokud je povoleno omezení stahování slovníků s chybami, "
                    + "slovníky s validačními chybami nelze stáhnout a endpoint vrací 400 s kódem ONTOLOGY_DOWNLOAD_BLOCKED_BY_VALIDATION "
                    + "a seznamem blokujících chyb. Slovník, který nesplňuje standard OFN Slovníky (včetně neúplných pojmů), "
                    + "nelze stáhnout: endpoint vrací 400 s kódem ONTOLOGY_DOWNLOAD_BLOCKED_BY_OFN a seznamem všech problémů. "
                    + "JSON-LD i TTL popisují tentýž graf. Vyžaduje přihlášení."
    )
    @GetMapping("/{ontologyId}/download")
    public ResponseEntity<Resource> downloadFile(
            @PathVariable Long ontologyId,
            @RequestParam String format
    ) {
        log.info("Ontology download requested, ontologyId: {}, format: {}", ontologyId, format);

        String normalizedFormat = format == null ? "" : format.toLowerCase();
        if (!SUPPORTED_DOWNLOAD_FORMATS.contains(normalizedFormat)) {
            throw new IllegalArgumentException("Nepodporovaný formát: " + format
                    + ". Podporované formáty: " + String.join(", ", SUPPORTED_DOWNLOAD_FORMATS) + ".");
        }

        if (!validationConfig.isEnableOntologyViolationDownload()) {
            OntologyRef metadata = ontologyService.getOntologyMetadata(ontologyId);
            ValidationReportDto validationReport = validationService.getValidationReport(metadata);
            if (validationReport != null) {
                List<ValidationResult> errors = validationReport.getResults().stream()
                        .filter(ValidationResult::isError)
                        .toList();
                if (!errors.isEmpty()) {
                    throw new OntologyDownloadBlockedException(
                            metadata.graphName(),
                            errors.size(),
                            errors.stream()
                                    .limit(OntologyDownloadBlockedException.MAX_LISTED_ERRORS)
                                    .map(OntologyController::toErrorSummary)
                                    .toList());
                }
            }
        }

        String content = ontologyDownloadService.downloadOntology(ontologyId, normalizedFormat);

        String filename = "ontology_" + ontologyId + "." + getFileExtension(normalizedFormat);
        String contentType = getContentType(normalizedFormat);

        ByteArrayResource resource = new ByteArrayResource(content.getBytes(StandardCharsets.UTF_8));

        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"").contentType(MediaType.parseMediaType(contentType)).contentLength(resource.contentLength()).body(resource);
    }

    @Operation(
            summary = "Detail slovníku",
            description = "Vrací kompletní detail slovníku včetně všech pojmů, jejich vztahů a metadat. Obsahuje také informace o odchylkách od publikované verze, pokud existuje. Vyžaduje přihlášení."
    )
    @GetMapping("/{slug}/detail")
    public ResponseEntity<ApiResponseDto<GetOntologyDto>> getOntologyDetail(@PathVariable String slug) {
        log.info("Ontology detail requested, ontologyId: {}", slug);

        GetOntologyDto ontologyDto = ontologyService.getOntologyDetailModel(slug);

        return ResponseEntity.ok().body(ApiResponseDto.success(ontologyDto, "Detail slovníku byl úspěšně načten."));
    }

    @Operation(
            summary = "Zpráva z poslední kontroly slovníku",
            description = "Vrací výsledky poslední uložené kontroly slovníku. Zpráva se ukládá při nahrání slovníku a při ručním spuštění kontroly; nevzniká automaticky při úpravě pojmů. "
                    + "Slovník, který dosud nebyl zkontrolován, vrací prázdný seznam výsledků. Vyžaduje přihlášení."
    )
    @GetMapping("/{slug}/validation-report")
    public ResponseEntity<ApiResponseDto<ValidationReportDto>> getValidationReport(@PathVariable String slug) {
        log.info("Ontology validation report requested, slug: {}", slug);

        OntologyRef ontologyMetadata = ontologyService.getOntologyMetadataBySlug(slug);
        ValidationReportDto report = validationService.getValidationReportOrEmpty(ontologyMetadata);

        return ResponseEntity.ok().body(ApiResponseDto.success(report, "Zpráva z kontroly slovníku byla úspěšně načtena."));
    }

    @Operation(
            summary = "Minimalistický seznam pojmů slovníku podle IRI",
            description = "Vrací minimalistický seznam pojmů slovníku (iri, slug, název) podle IRI slovníku. " +
                    "Parametr source určuje zdroj: ISMD (lokální úložiště – položky obsahují slug pro navigaci) " +
                    "nebo NKD (Národní katalog dat – položky obsahují pouze IRI). Zdroj NKD je veřejný, " +
                    "zdroj ISMD vyžaduje přihlášení (jinak 401)."
    )
    @GetMapping("/concepts")
    public ResponseEntity<ApiResponseDto<List<MinimalConceptDto>>> getConceptsByIri(
            @Parameter(description = "IRI slovníku", required = true)
            @RequestParam String iri,
            @Parameter(description = "Zdroj: ISMD nebo NKD", required = true)
            @RequestParam SearchSource source,
            @AuthenticationPrincipal SecurityUser securityUser
    ) {
        log.info("Ontology concepts requested, iri: {}, source: {}", iri, source);
        if (securityUser == null && source != SearchSource.NKD) {
            throw new SecurityException("Pojmy slovníku ISMD jsou dostupné jen přihlášeným uživatelům.");
        }

        List<MinimalConceptDto> concepts = ontologyService.getConceptsByIri(iri, source);

        return ResponseEntity.ok().body(ApiResponseDto.success(concepts, "Seznam pojmů byl úspěšně načten."));
    }

    @Operation(
            summary = "Doplnění metadat referencovaných pojmů",
            description = "Pro zadaná IRI vrací název pojmu, slug, IRI a název mateřského slovníku a zdroj "
                    + "(ISMD/NKD). Slouží plátnu diagramu k vykreslení pojmů z jiných slovníků, které detail "
                    + "slovníku vrací jen jako holá IRI. IRI datových typů (xsd:*, rdfs:Literal) se přeskakují "
                    + "— nejde o pojmy. Nerozpoznaná IRI v odpovědi chybí, nejde o chybu. Vyžaduje přihlášení."
    )
    @PostMapping("/concepts/resolve")
    public ResponseEntity<ApiResponseDto<ResolveConceptsResponse>> resolveConceptReferences(
            @Valid @RequestBody ResolveConceptsRequest request) {

        List<String> conceptIris = request.iris().stream()
                .filter(OntologyController::isResolvableConceptIri)
                .toList();
        log.info("Concept reference resolution requested, count: {} ({} after dropping datatypes)",
                request.iris().size(), conceptIris.size());

        Map<String, ResolvedConceptDto> resolved =
                referencedConceptResolutionEngine.resolveAllForDisplay(conceptIris);

        return ResponseEntity.ok().body(ApiResponseDto.success(
                new ResolveConceptsResponse(resolved),
                "Metadata referencovaných pojmů byla úspěšně načtena."));
    }

    /**
     * Whether the IRI denotes a concept worth resolving. A property's {@code rdfs:range} is often a
     * datatype rather than a concept — {@code xsd:string}, {@code rdfs:Literal} — which no vocabulary
     * defines, so resolving it is a guaranteed miss. Filtered on the namespace rather than an
     * enumeration of known datatypes, so {@code xsd:date} needs no code change; the CURIE form
     * ({@code "xsd:string"}, which OFN exports use) fails the absolute-IRI test on its own.
     */
    private static boolean isResolvableConceptIri(String iri) {
        if (iri == null || !(iri.startsWith("http://") || iri.startsWith("https://"))) {
            return false;
        }
        return !iri.startsWith(XSD_NAMESPACE) && !iri.startsWith(RDFS_NAMESPACE);
    }

    @Operation(
            summary = "Seznam slovníků",
            description = "Vrací stránku slovníků. Filtry jsou volitelné a kombinují se: uživatel, stav publikace, "
                    + "konkrétní slugy (nejvýše 6), IRI grafu a text `q`, který se hledá v názvu, popisu a slugu "
                    + "bez ohledu na velikost písmen a diakritiku. `totalCount` počítá všechny vyhovující slovníky. "
                    + "Vyžaduje přihlášení."
    )
    @GetMapping("/list")
    public ResponseEntity<ApiResponseDto<PageDto<OntologySummaryDto>>> getOntologyList(
            @RequestParam(required = false) String userId,
            @RequestParam(required = false) Boolean isPublished,
            @Parameter(description = "Jen slovníky s těmito slugy (nejvýše 6)")
            @RequestParam(required = false) List<String> slugs,
            @Parameter(description = "Jen slovník s tímto IRI grafu")
            @RequestParam(required = false) String graphName,
            @Parameter(description = "Text hledaný v názvu, popisu a slugu")
            @RequestParam(required = false) String q,
            @Parameter(description = "Řazení: NAME (podle českého názvu, výchozí) nebo UPDATED (naposledy upravené první)")
            @RequestParam(defaultValue = "NAME") OntologyListSort sort,
            @Parameter(description = "Maximální počet výsledků na stránku (1-100)")
            @RequestParam(defaultValue = "20") int limit,
            @Parameter(description = "Offset pro stránkování")
            @RequestParam(defaultValue = "0") int offset
    ) {
        log.info("Ontology list requested, userId: {}, isPublished: {}, slugs: {}, graphName: {}, q: {}, sort: {}, "
                + "limit: {}, offset: {}", userId, isPublished, slugs, graphName, q, sort, limit, offset);
        PageDto<OntologySummaryDto> page = ontologyService.list(
                new OntologyListQuery(userId, isPublished, slugs, graphName, q, sort), new PageParams(limit, offset));
        return ResponseEntity.ok().body(ApiResponseDto.success(page, "Žádost o seznam slovníků proběhla úspěšně."));
    }

    @Operation(
            summary = "Validace slovníku",
            description = "Spustí validaci slovníku proti pravidlům SHACL/SKOS prostřednictvím externí validační služby. Výsledky validace jsou uloženy do databáze. Vyžaduje oprávnění vlastníka nebo administrátora."
    )
    @PostMapping("{slug}/validate")
    @PreAuthorize("@ontologySecurityService.belongsToUserBySlug(#slug)")
    public ResponseEntity<ApiResponseDto<ValidationReport>> validateOntology(
            @PathVariable String slug,
            @AuthenticationPrincipal SecurityUser securityUser
    ) {
        // Resolved from the slug the ownership check ran on; the client never names the target.
        OntologyRef ontologyMetadata = ontologyService.getOntologyMetadataBySlug(slug);
        log.info("Ontology validation requested, slug: {}, ontologyIRI: {}", slug, ontologyMetadata.graphName());

        String ttlContent = ontologyService.getTtlContentFromOntology(ontologyMetadata);

        Optional<ValidationReport> validationReport = validationClient.requestValidation(ttlContent, ontologyMetadata.graphName());

        ValidationReport report = validationReport.orElseThrow(() -> {
            log.warn("Validation report not received for ontology: {}", ontologyMetadata.graphName());
            return new ValidationServiceUnavailableException("Validační služba",
                    "Validační služba nevrátila odpověď.");
        });
        validationService.saveValidationReport(report, ontologyMetadata, securityUser.getUserId());

        return ResponseEntity.ok().body(ApiResponseDto.success(report, "Validace proběhla úspěšně."));
    }

    private static ValidationErrorSummaryDto toErrorSummary(ValidationResult result) {
        return new ValidationErrorSummaryDto(
                result.ruleName(),
                result.message(),
                result.focusNodeUri(),
                result.getFocusNodeName(),
                result.resultPathUri());
    }

    private String getFileExtension(String format) {
        return switch (format) {
            case "json-ld" -> "jsonld";
            case "ttl" -> "ttl";
            default -> throw new IllegalStateException("Unreachable: format validated by SUPPORTED_DOWNLOAD_FORMATS");
        };
    }

    private String getContentType(String format) {
        return switch (format) {
            case "json-ld" -> "application/ld+json";
            case "ttl" -> "text/turtle";
            default -> throw new IllegalStateException("Unreachable: format validated by SUPPORTED_DOWNLOAD_FORMATS");
        };
    }
}
