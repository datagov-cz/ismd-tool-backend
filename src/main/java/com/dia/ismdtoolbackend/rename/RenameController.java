package com.dia.ismdtoolbackend.rename;

import com.dia.ismdtoolbackend.controller.dto.ApiResponseDto;
import com.dia.ismdtoolbackend.rename.dto.RenameImpactDto;
import com.dia.ismdtoolbackend.rename.dto.RenameImpactRequest;
import com.dia.ismdtoolbackend.rename.dto.RenamedReferenceDto;
import com.dia.ismdtoolbackend.service.impl.RenameImpactService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Rename notifications: the pre-save check for the user who renames, and the read of references left on renamed
 * IRIs for the editors of other vocabularies. Information only; nothing here writes.
 *
 * <p>Every path must be registered in {@code SecurityConfig}'s authenticated chain or it 403s at {@code denyAll()}.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class RenameController {

    private final RenameImpactService renameImpactService;
    private final RenamedReferencesReader renamedReferencesReader;

    @Operation(summary = "Dopad přejmenování pojmu",
            description = "Pro navržený název vrátí původní a nové IRI pojmu a počet pojmů z jiných slovníků a z NKD, "
                    + "které na původní IRI odkazují. Nic neukládá. Při renamed=false se IRI nemění a nic se "
                    + "neověřuje. Vyžaduje oprávnění upravit pojem.")
    @PostMapping("/api/concept/{conceptId}/rename-impact")
    @PreAuthorize("@ontologySecurityService.canModifyConcept(#conceptId)")
    public ResponseEntity<ApiResponseDto<RenameImpactDto>> conceptRenameImpact(
            @PathVariable Long conceptId, @Valid @RequestBody RenameImpactRequest request) {
        log.info("Concept rename impact requested, conceptId: {}", conceptId);
        RenameImpactDto impact = renameImpactService.forConcept(conceptId, request.nameModel());
        logImpact(impact);
        return ResponseEntity.ok(ApiResponseDto.success(impact, "Dopad přejmenování pojmu"));
    }

    @Operation(summary = "Dopad přejmenování slovníku",
            description = "Pro navržený název vrátí původní a nové IRI slovníku, počet pojmů, které se s ním přesunou, "
                    + "a počet pojmů z jiných slovníků a z NKD, které na slovník nebo jeho pojmy odkazují. Nic neukládá. "
                    + "Vyžaduje oprávnění upravit slovník.")
    @PostMapping("/api/ontology/{ontologyId}/rename-impact")
    @PreAuthorize("@ontologySecurityService.canModify(#ontologyId)")
    public ResponseEntity<ApiResponseDto<RenameImpactDto>> vocabularyRenameImpact(
            @PathVariable Long ontologyId, @Valid @RequestBody RenameImpactRequest request) {
        log.info("Vocabulary rename impact requested, ontologyId: {}", ontologyId);
        RenameImpactDto impact = renameImpactService.forVocabulary(ontologyId, request.nameModel());
        logImpact(impact);
        return ResponseEntity.ok(ApiResponseDto.success(impact, "Dopad přejmenování slovníku"));
    }

    @Operation(summary = "Odkazy na přejmenované pojmy",
            description = "Trojice slovníku, které stále odkazují na IRI, jež přejmenování odstranilo. Řetěz "
                    + "přejmenování je dohledán k poslednímu IRI; IRI, které opět existuje, se nehlásí. Pouze informace: "
                    + "odkaz se nemění. Vyžaduje přihlášení.")
    @GetMapping("/api/ontology/{slug}/renamed-references")
    public ResponseEntity<ApiResponseDto<List<RenamedReferenceDto>>> renamedReferences(@PathVariable String slug) {
        return ResponseEntity.ok(ApiResponseDto.success(renamedReferencesReader.forVocabulary(slug),
                "Odkazy na přejmenované pojmy"));
    }

    private static void logImpact(RenameImpactDto impact) {
        log.info("Rename impact: renamed {}, {} -> {}, ISMD vocabularies {}, NKD references {} (answered {})",
                impact.renamed(), impact.oldIri(), impact.newIri(), impact.ismd().size(), impact.nkdReferences(),
                impact.nkdAnswered());
    }
}
