package com.dia.ismdtoolbackend.rename;

import com.dia.ismdtoolbackend.config.security.WithMockSecurityUser;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.rename.dto.RenameImpactDto;
import com.dia.ismdtoolbackend.rename.dto.RenamedReferenceDto;
import com.dia.ismdtoolbackend.service.impl.RenameImpactService;
import com.dia.ismdtoolbackend.testsupport.web.ControllerSliceTest;
import com.dia.ismdtoolbackend.testsupport.web.StubOntologySecurityService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Rename notifications over HTTP: the two pre-save checks with their edit rights, and the read. */
@ControllerSliceTest(controllers = RenameController.class)
@WithMockSecurityUser(userId = "u1", roles = {"ROLE_USER"})
class RenameControllerTest {

    private static final String BODY = "{\"nameModel\":{\"name\":{\"cs\":\"Vagon\"}}}";
    private static final RenameImpactDto IMPACT = new RenameImpactDto(true, "https://x.cz/v/pojem/vůz",
            "https://x.cz/v/pojem/vagon", 0,
            List.of(new RenameImpactDto.ReferencingVocabularyDto(13L, "sklad", "https://x.cz/sklad", "Sklad", 2)),
            1, false);

    @Autowired private MockMvc mockMvc;
    @Autowired private StubOntologySecurityService ontologySecurity;
    @MockitoBean private RenameImpactService impact;
    @MockitoBean private RenamedReferencesReader reader;

    private static boolean vagon(NameModel names) {
        return Map.of("cs", "Vagon").equals(names.getName());
    }

    @Test
    void conceptImpact_passesTheNamesAndReturnsTheCounts() throws Exception {
        when(impact.forConcept(eq(5L), argThat(RenameControllerTest::vagon))).thenReturn(IMPACT);

        mockMvc.perform(post("/api/concept/5/rename-impact").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.renamed").value(true))
                .andExpect(jsonPath("$.data.newIri").value("https://x.cz/v/pojem/vagon"))
                .andExpect(jsonPath("$.data.ismd[0].slug").value("sklad"))
                .andExpect(jsonPath("$.data.ismd[0].references").value(2))
                .andExpect(jsonPath("$.data.nkdReferences").value(1))
                .andExpect(jsonPath("$.data.nkdAnswered").value(false));
    }

    @Test
    void vocabularyImpact_passesTheNames() throws Exception {
        when(impact.forVocabulary(eq(12L), argThat(RenameControllerTest::vagon))).thenReturn(IMPACT);

        mockMvc.perform(post("/api/ontology/12/rename-impact").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.oldIri").value("https://x.cz/v/pojem/vůz"));
    }

    @Test
    void impact_withoutEditRight_isForbidden() throws Exception {
        ontologySecurity.denyModify();

        mockMvc.perform(post("/api/concept/5/rename-impact").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/ontology/12/rename-impact").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isForbidden());
        verifyNoInteractions(impact);
    }

    @Test
    void impact_withoutNames_isRejected() throws Exception {
        mockMvc.perform(post("/api/concept/5/rename-impact").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(impact);
    }

    @Test
    void renamedReferences_listTheVocabularysReferences() throws Exception {
        when(reader.forVocabulary("sklad")).thenReturn(List.of(new RenamedReferenceDto("https://x.cz/sklad/pojem/veze",
                "veze", "http://www.w3.org/2000/01/rdf-schema#range", "https://x.cz/v/pojem/vůz", "Vůz",
                "https://x.cz/v/pojem/vagon", "Vagon", "https://x.cz/v", "V", RenamedReferenceStatus.RENAMED,
                RenamedEntityType.CONCEPT, RenameCause.CONCEPT_RENAME, Instant.parse("2026-12-03T10:00:00Z"),
                null, null)));

        mockMvc.perform(get("/api/ontology/sklad/renamed-references"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].oldIri").value("https://x.cz/v/pojem/vůz"))
                .andExpect(jsonPath("$.data[0].currentName").value("Vagon"))
                .andExpect(jsonPath("$.data[0].status").value("RENAMED"))
                .andExpect(jsonPath("$.data[0].renamedAt").value("2026-12-03T10:00:00Z"));
    }
}
