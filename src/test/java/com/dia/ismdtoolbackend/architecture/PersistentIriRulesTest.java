package com.dia.ismdtoolbackend.architecture;

import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.utility.URIGenerator;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/** The IRI of a concept or vocabulary is set when its row is created or uploaded, and never again. */
class PersistentIriRulesTest {

    private static final String UPLOAD = "UploadMetadataWriter";
    private static final String CREATE_VOCABULARY = "OntologyCreateOperation";
    private static final String CREATE_CONCEPT = "ConceptMetadataFactory";

    private static final Pattern ROW_UPDATE = Pattern.compile(
            "\\bupdate\\s+(\\w+\\.)?(ConceptMetadataEntity|OntologyMetadataEntity|concepts|ontologies)\\b"
                    + "((?!\\bwhere\\b).)*\\b(conceptIri|concept_iri|graphName|graph_name)\\s*=",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final JavaClasses MAIN_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.dia.ismdtoolbackend");

    static Stream<Arguments> setters() {
        return Stream.of(
                Arguments.of(ConceptMetadataEntity.class, "setConceptIri", Set.of(UPLOAD, CREATE_CONCEPT)),
                Arguments.of(ConceptMetadataEntity.class, "setGraphName", Set.of(UPLOAD, CREATE_CONCEPT)),
                Arguments.of(OntologyMetadataEntity.class, "setGraphName", Set.of(UPLOAD, CREATE_VOCABULARY)));
    }

    @ParameterizedTest
    @MethodSource("setters")
    void onlyCreateAndUploadSetAnIri(Class<?> entity, String setter, Set<String> allowed) {
        assertThat(callers(entity, setter).stream().map(JavaCodeUnit::getOwner).map(JavaClass::getSimpleName)
                .collect(Collectors.toSet())).isEqualTo(allowed);
    }

    /** Inside those classes too, the row that gets its IRI is one the same method has just built. */
    @ParameterizedTest
    @MethodSource("setters")
    void anIriIsSetOnANewRow(Class<?> entity, String setter, Set<String> allowed) {
        assertThat(callers(entity, setter)).isNotEmpty().allSatisfy(caller ->
                assertThat(caller.getConstructorCallsFromSelf())
                        .as("%s sets an IRI on a row it did not build", caller.getFullName())
                        .anyMatch(call -> call.getTargetOwner().isEquivalentTo(entity)));
    }

    /** The fields themselves are written by their setter only. */
    @ParameterizedTest
    @CsvSource({"conceptIri", "graphName"})
    void theFieldsAreWrittenBySettersOnly(String field) {
        List<JavaAccess<?>> writes = Stream.of(ConceptMetadataEntity.class, OntologyMetadataEntity.class)
                .map(MAIN_CLASSES::get)
                .flatMap(entity -> entity.tryGetField(field).stream())
                .<JavaAccess<?>>flatMap(f -> f.getAccessesToSelf().stream()
                        .filter(access -> access.getAccessType().name().equals("SET")))
                .toList();

        assertThat(writes).isNotEmpty().allSatisfy(write ->
                assertThat(write.getOrigin().getName()).startsWith("set"));
    }

    @Test
    void noQueryUpdatesAnIri() {
        List<String> queries = MAIN_CLASSES.stream().flatMap(c -> c.getMethods().stream())
                .filter(method -> method.isAnnotatedWith(Query.class))
                .map(method -> method.getAnnotationOfType(Query.class).value())
                .toList();

        assertThat(queries).isNotEmpty().noneMatch(query -> ROW_UPDATE.matcher(query).find());
    }

    /** The pattern above matches what it is meant to, in JPQL and in SQL. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "update ConceptMetadataEntity c set c.conceptIri = :iri where c.id = :id           | true",
            "UPDATE ismd_schema.ontologies SET slug = :s, graph_name = :iri WHERE id = :id     | true",
            "select c from ConceptMetadataEntity c where c.conceptIri = :iri                   | false",
            "update OntologyMetadataEntity o set o.userId = :u where o.graphName = :graph      | false",
            "select o from OntologyMetadataEntity o where o.graphName = :graph                 | false"})
    void theQueryPatternRecognisesAnIriUpdate(String query, boolean matches) {
        assertThat(ROW_UPDATE.matcher(query).find()).isEqualTo(matches);
    }

    /** Building a concept or vocabulary IRI is part of creating one; an edit has none to build. */
    @Test
    void onlyCreateBuildsIris() {
        noClasses().that().resideOutsideOfPackage("..utility.creator..")
                .and().doNotHaveSimpleName(CREATE_VOCABULARY)
                .and().doNotHaveFullyQualifiedName(URIGenerator.class.getName())
                .should().dependOnClassesThat().areAssignableTo(URIGenerator.class)
                .check(MAIN_CLASSES);
    }

    /** Calls and method references. */
    private static Set<JavaCodeUnit> callers(Class<?> entity, String setter) {
        return MAIN_CLASSES.get(entity).getMethod(setter, String.class).getAccessesToSelf().stream()
                .map(JavaAccess::getOrigin).collect(Collectors.toSet());
    }
}
