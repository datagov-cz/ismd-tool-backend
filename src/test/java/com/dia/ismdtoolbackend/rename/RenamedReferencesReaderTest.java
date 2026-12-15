package com.dia.ismdtoolbackend.rename;

import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.rename.dto.RenamedReferenceDto;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RenamedReferencesReaderTest {

    private static final String SKLAD = "https://slovník.gov.cz/sklad";
    private static final String PREPRAVA = "https://slovník.gov.cz/přeprava";
    private static final String ZBOZI = "https://slovník.gov.cz/zboží";
    private static final String VEZE = SKLAD + "/pojem/veze";
    private static final Instant T0 = Instant.parse("2026-12-03T10:00:00Z");

    private final OntologyMetadataRepository ontologies = mock(OntologyMetadataRepository.class);
    private final ConceptMetadataRepository concepts = mock(ConceptMetadataRepository.class);
    private final RenameEventRepository events = mock(RenameEventRepository.class);
    private final JenaTDB2Repository tdb2 = mock(JenaTDB2Repository.class);
    private final RenamedReferencesReader reader = new RenamedReferencesReader(ontologies, concepts, events, tdb2);

    private final List<RenameEvent> rows = new ArrayList<>();
    private final List<ConceptMetadataEntity> liveConcepts = new ArrayList<>();
    private final List<OntologyMetadataEntity> liveVocabularies = new ArrayList<>();
    private final Model sklad = ModelFactory.createDefaultModel();
    private final Model metadata = ModelFactory.createDefaultModel();

    @BeforeEach
    void setUp() {
        OntologyMetadataEntity skladRow = vocabulary(13L, SKLAD);
        when(ontologies.findBySlug("sklad")).thenReturn(Optional.of(skladRow));
        when(tdb2.fetchGraph(SKLAD)).thenReturn(sklad);
        when(tdb2.fetchMetadataProperties(anyList())).thenReturn(metadata);
        when(events.findByOldIriInOrderByRenamedAtAscIdAsc(anyCollection())).thenAnswer(call -> {
            Collection<String> iris = call.getArgument(0);
            return rows.stream().filter(e -> iris.contains(e.getOldIri()))
                    .sorted(Comparator.comparing(RenameEvent::getRenamedAt).thenComparing(RenameEvent::getId)).toList();
        });
        when(events.findByOntologyIdAndRenamedAtAndEntityType(any(), any(), eq(RenamedEntityType.VOCABULARY)))
                .thenAnswer(call -> rows.stream().filter(e -> e.getOntologyId().equals(call.getArgument(0))
                        && e.getRenamedAt().equals(call.getArgument(1))
                        && e.getEntityType() == RenamedEntityType.VOCABULARY).toList());
        when(concepts.findByConceptIriIn(anyList())).thenAnswer(call -> {
            List<String> iris = call.getArgument(0);
            return liveConcepts.stream().filter(c -> iris.contains(c.getConceptIri())).toList();
        });
        when(ontologies.findAllByGraphNameIn(anyList())).thenAnswer(call -> {
            List<String> iris = call.getArgument(0);
            return liveVocabularies.stream().filter(v -> iris.contains(v.getGraphName())).toList();
        });
        concept(VEZE, "veze", SKLAD);
        label(sklad.createResource(VEZE), "veze");
    }

    private static OntologyMetadataEntity vocabulary(Long id, String graph) {
        OntologyMetadataEntity row = new OntologyMetadataEntity();
        row.setId(id);
        row.setGraphName(graph);
        row.setSlug(graph.substring(graph.lastIndexOf('/') + 1));
        return row;
    }

    private void liveVocabulary(String graph, String name) {
        liveVocabularies.add(vocabulary((long) liveVocabularies.size() + 100, graph));
        label(metadata.createResource(graph), name);
    }

    private void concept(String iri, String name, String graph) {
        ConceptMetadataEntity row = new ConceptMetadataEntity();
        row.setConceptIri(iri);
        row.setConceptName(name);
        row.setGraphName(graph);
        liveConcepts.add(row);
    }

    private static void label(Resource resource, String cs) {
        resource.addProperty(SKOS.prefLabel, cs, "cs");
    }

    private void rename(int minutes, RenameCause cause, RenamedEntityType type, String oldIri, String newIri,
                        String oldName, String newName, String graph) {
        RenameEvent row = new RenameEvent();
        row.setId((long) rows.size() + 1);
        row.setRenamedAt(T0.plusSeconds(60L * minutes));
        row.setActorId("sub");
        row.setCause(cause);
        row.setEntityType(type);
        row.setOldIri(oldIri);
        row.setNewIri(newIri);
        row.setOldName(oldName);
        row.setNewName(newName);
        row.setOntologyId(12L);
        row.setGraphName(graph);
        rows.add(row);
    }

    private void conceptRename(int minutes, String oldIri, String newIri, String oldName, String newName, String graph) {
        rename(minutes, RenameCause.CONCEPT_RENAME, RenamedEntityType.CONCEPT, oldIri, newIri, oldName, newName, graph);
    }

    /** {@code veze} ranges over {@code target}. */
    private void vezeRangesOver(String target) {
        sklad.createResource(VEZE).addProperty(RDFS.range, sklad.createResource(target));
    }

    @Test
    void aReferenceToARenamedConcept_namesWhereItIsNow() {
        vezeRangesOver(PREPRAVA + "/pojem/vůz");
        conceptRename(0, PREPRAVA + "/pojem/vůz", PREPRAVA + "/pojem/vagon", "Vůz", "Vagon", PREPRAVA);
        concept(PREPRAVA + "/pojem/vagon", "Vagon", PREPRAVA);
        liveVocabulary(PREPRAVA, "Přeprava");

        assertThat(reader.forVocabulary("sklad")).singleElement().satisfies(ref -> {
            assertThat(ref.referrerIri()).isEqualTo(VEZE);
            assertThat(ref.referrerName()).isEqualTo("veze");
            assertThat(ref.property()).isEqualTo(RDFS.range.getURI());
            assertThat(ref.oldIri()).isEqualTo(PREPRAVA + "/pojem/vůz");
            assertThat(ref.oldName()).isEqualTo("Vůz");
            assertThat(ref.currentIri()).isEqualTo(PREPRAVA + "/pojem/vagon");
            assertThat(ref.currentName()).isEqualTo("Vagon");
            assertThat(ref.vocabularyIri()).isEqualTo(PREPRAVA);
            assertThat(ref.vocabularyName()).isEqualTo("Přeprava");
            assertThat(ref.status()).isEqualTo(RenamedReferenceStatus.RENAMED);
            assertThat(ref.cause()).isEqualTo(RenameCause.CONCEPT_RENAME);
            assertThat(ref.renamedAt()).isEqualTo(T0);
            assertThat(ref.oldVocabularyName()).isNull();
        });
    }

    /** The smoke's chain: Vůz → Vagon, Přeprava → Zboží, Vagon → Vůz. */
    @Test
    void aChainIsFollowedToItsLastIri_throughAVocabularyRename() {
        vezeRangesOver(PREPRAVA + "/pojem/vůz");
        conceptRename(0, PREPRAVA + "/pojem/vůz", PREPRAVA + "/pojem/vagon", "Vůz", "Vagon", PREPRAVA);
        rename(1, RenameCause.VOCABULARY_RENAME, RenamedEntityType.VOCABULARY, PREPRAVA, ZBOZI, "Přeprava", "Zboží", ZBOZI);
        rename(1, RenameCause.VOCABULARY_RENAME, RenamedEntityType.CONCEPT, PREPRAVA + "/pojem/vagon",
                ZBOZI + "/pojem/vagon", "Vagon", "Vagon", ZBOZI);
        conceptRename(2, ZBOZI + "/pojem/vagon", ZBOZI + "/pojem/vůz", "Vagon", "Vůz", ZBOZI);
        concept(ZBOZI + "/pojem/vůz", "Vůz", ZBOZI);
        liveVocabulary(ZBOZI, "Zboží");

        assertThat(reader.forVocabulary("sklad")).singleElement().satisfies(ref -> {
            assertThat(ref.currentIri()).isEqualTo(ZBOZI + "/pojem/vůz");
            assertThat(ref.currentName()).isEqualTo("Vůz");
            assertThat(ref.vocabularyName()).isEqualTo("Zboží");
            assertThat(ref.renamedAt()).as("when the referenced IRI went away").isEqualTo(T0);
        });
    }

    @Test
    void manyReferencesFromOneVocabularyRename_readItsRowOnce() {
        rename(0, RenameCause.VOCABULARY_RENAME, RenamedEntityType.VOCABULARY, PREPRAVA, ZBOZI, "Přeprava", "Zboží", ZBOZI);
        liveVocabulary(ZBOZI, "Zboží");
        for (String name : List.of("kolo", "vůz", "náprava")) {
            vezeRangesOver(PREPRAVA + "/pojem/" + name);
            rename(0, RenameCause.VOCABULARY_RENAME, RenamedEntityType.CONCEPT, PREPRAVA + "/pojem/" + name,
                    ZBOZI + "/pojem/" + name, name, name, ZBOZI);
            concept(ZBOZI + "/pojem/" + name, name, ZBOZI);
        }

        assertThat(reader.forVocabulary("sklad")).hasSize(3)
                .allSatisfy(ref -> assertThat(ref.newVocabularyName()).isEqualTo("Zboží"));
        verify(events, times(1)).findByOntologyIdAndRenamedAtAndEntityType(any(), any(), any());
    }

    @Test
    void aVocabularyRename_carriesTheVocabularysOldAndNewName() {
        vezeRangesOver(PREPRAVA + "/pojem/kolo");
        rename(0, RenameCause.VOCABULARY_RENAME, RenamedEntityType.VOCABULARY, PREPRAVA, ZBOZI, "Přeprava", "Zboží", ZBOZI);
        rename(0, RenameCause.VOCABULARY_RENAME, RenamedEntityType.CONCEPT, PREPRAVA + "/pojem/kolo",
                ZBOZI + "/pojem/kolo", "Kolo", "Kolo", ZBOZI);
        concept(ZBOZI + "/pojem/kolo", "Kolo", ZBOZI);
        liveVocabulary(ZBOZI, "Zboží");

        assertThat(reader.forVocabulary("sklad")).singleElement().satisfies(ref -> {
            assertThat(ref.cause()).isEqualTo(RenameCause.VOCABULARY_RENAME);
            assertThat(ref.entityType()).isEqualTo(RenamedEntityType.CONCEPT);
            assertThat(ref.oldVocabularyName()).isEqualTo("Přeprava");
            assertThat(ref.newVocabularyName()).isEqualTo("Zboží");
        });
    }

    @Test
    void aReferenceToARenamedVocabulary_isReported() {
        sklad.createResource(SKLAD).addProperty(OWL2.imports, sklad.createResource(PREPRAVA));
        rename(0, RenameCause.VOCABULARY_RENAME, RenamedEntityType.VOCABULARY, PREPRAVA, ZBOZI, "Přeprava", "Zboží", ZBOZI);
        liveVocabulary(ZBOZI, "Zboží");

        assertThat(reader.forVocabulary("sklad")).singleElement().satisfies(ref -> {
            assertThat(ref.entityType()).isEqualTo(RenamedEntityType.VOCABULARY);
            assertThat(ref.currentIri()).isEqualTo(ZBOZI);
            assertThat(ref.currentName()).isEqualTo("Zboží");
            assertThat(ref.status()).isEqualTo(RenamedReferenceStatus.RENAMED);
        });
    }

    @Test
    void renamedThenDeleted_isReportedWithTheLastKnownName() {
        vezeRangesOver(PREPRAVA + "/pojem/vůz");
        conceptRename(0, PREPRAVA + "/pojem/vůz", PREPRAVA + "/pojem/vagon", "Vůz", "Vagon", PREPRAVA);

        assertThat(reader.forVocabulary("sklad")).singleElement().satisfies(ref -> {
            assertThat(ref.status()).isEqualTo(RenamedReferenceStatus.RENAMED_THEN_DELETED);
            assertThat(ref.currentName()).isEqualTo("Vagon");
            assertThat(ref.vocabularyIri()).isNull();
        });
    }

    @Test
    void renamedAndBack_isNotReported() {
        vezeRangesOver(PREPRAVA + "/pojem/vůz");
        conceptRename(0, PREPRAVA + "/pojem/vůz", PREPRAVA + "/pojem/vagon", "Vůz", "Vagon", PREPRAVA);
        conceptRename(1, PREPRAVA + "/pojem/vagon", PREPRAVA + "/pojem/vůz", "Vagon", "Vůz", PREPRAVA);
        concept(PREPRAVA + "/pojem/vůz", "Vůz", PREPRAVA);

        assertThat(reader.forVocabulary("sklad")).isEmpty();
    }

    @Test
    void anOldIriTakenByANewConcept_isNotReported() {
        vezeRangesOver(PREPRAVA + "/pojem/vůz");
        conceptRename(0, PREPRAVA + "/pojem/vůz", PREPRAVA + "/pojem/vagon", "Vůz", "Vagon", PREPRAVA);
        concept(PREPRAVA + "/pojem/vůz", "Vůz", PREPRAVA);

        assertThat(reader.forVocabulary("sklad")).isEmpty();
    }

    /** A deleted vocabulary's rename history names the IRI; a re-upload keeps it here as an inert reference target. */
    @Test
    void anOwnInertConceptDescribedInThisGraph_isNotReported() {
        String inert = SKLAD + "/pojem/program";
        vezeRangesOver(inert);
        label(sklad.createResource(inert), "Program");
        conceptRename(0, inert, "https://slovník.gov.cz/jinde/pojem/program", "Program", "Program", SKLAD);

        assertThat(reader.forVocabulary("sklad")).isEmpty();
    }

    @Test
    void anOwnIriWithoutABodyHere_isStillReported() {
        vezeRangesOver(SKLAD + "/pojem/program");
        conceptRename(0, SKLAD + "/pojem/program", "https://slovník.gov.cz/jinde/pojem/program", "Program", "Program", SKLAD);

        assertThat(reader.forVocabulary("sklad")).singleElement()
                .satisfies(ref -> assertThat(ref.oldIri()).isEqualTo(SKLAD + "/pojem/program"));
    }

    @Test
    void aForeignConceptDescribedInPlace_isStillReported() {
        vezeRangesOver(PREPRAVA + "/pojem/vůz");
        label(sklad.createResource(PREPRAVA + "/pojem/vůz"), "Vůz");
        conceptRename(0, PREPRAVA + "/pojem/vůz", PREPRAVA + "/pojem/vagon", "Vůz", "Vagon", PREPRAVA);
        concept(PREPRAVA + "/pojem/vagon", "Vagon", PREPRAVA);

        assertThat(reader.forVocabulary("sklad")).singleElement()
                .satisfies(ref -> assertThat(ref.oldIri()).isEqualTo(PREPRAVA + "/pojem/vůz"));
    }

    @Test
    void aRenameLoop_ends() {
        vezeRangesOver(PREPRAVA + "/pojem/a");
        conceptRename(0, PREPRAVA + "/pojem/a", PREPRAVA + "/pojem/b", "A", "B", PREPRAVA);
        conceptRename(1, PREPRAVA + "/pojem/b", PREPRAVA + "/pojem/c", "B", "C", PREPRAVA);
        conceptRename(2, PREPRAVA + "/pojem/c", PREPRAVA + "/pojem/b", "C", "B", PREPRAVA);
        concept(PREPRAVA + "/pojem/b", "B", PREPRAVA);

        assertThat(reader.forVocabulary("sklad")).singleElement()
                .extracting(RenamedReferenceDto::currentIri).isEqualTo(PREPRAVA + "/pojem/b");
    }

    @Test
    void aReferenceInsideABlankNode_isReportedOnTheConceptHoldingIt() {
        Resource restriction = sklad.createResource();
        restriction.addProperty(OWL2.someValuesFrom, sklad.createResource(PREPRAVA + "/pojem/vůz"));
        sklad.createResource(VEZE).addProperty(RDFS.subClassOf, restriction);
        conceptRename(0, PREPRAVA + "/pojem/vůz", PREPRAVA + "/pojem/vagon", "Vůz", "Vagon", PREPRAVA);
        concept(PREPRAVA + "/pojem/vagon", "Vagon", PREPRAVA);

        assertThat(reader.forVocabulary("sklad")).singleElement().satisfies(ref -> {
            assertThat(ref.referrerIri()).isEqualTo(VEZE);
            assertThat(ref.property()).isEqualTo(OWL2.someValuesFrom.getURI());
        });
    }

    @Test
    void nothingRenamed_readsNoMore() {
        vezeRangesOver(PREPRAVA + "/pojem/vůz");

        assertThat(reader.forVocabulary("sklad")).isEmpty();
        verify(concepts, never()).findByConceptIriIn(anyList());
        verify(tdb2, never()).fetchMetadataProperties(anyList());
    }

    @Test
    void anUnknownSlug_isNotFound() {
        assertThatThrownBy(() -> reader.forVocabulary("nic")).isInstanceOf(OntologyNotFoundException.class);
    }
}
