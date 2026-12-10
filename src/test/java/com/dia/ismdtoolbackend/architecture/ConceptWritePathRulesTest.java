package com.dia.ismdtoolbackend.architecture;

import com.dia.ismdtoolbackend.outbox.OutboxEntry;
import com.dia.ismdtoolbackend.outbox.OutboxWriter;
import com.dia.ismdtoolbackend.repository.JenaTDB2Repository;
import com.dia.ismdtoolbackend.utility.creator.ConceptCreator;
import com.dia.ismdtoolbackend.utility.creator.OntologyModelFactory;
import com.dia.ismdtoolbackend.utility.editor.ConceptEditor;
import com.dia.ismdtoolbackend.utility.editor.OntologyEditor;
import com.dia.ismdtoolbackend.utility.validation.ConceptInputValidator;
import com.dia.ismdtoolbackend.utility.validation.OntologyInputValidator;
import com.dia.ismdtoolbackend.utility.validation.ValidVocabulary;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import org.apache.jena.rdf.model.Resource;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.apache.jena.rdfconnection.RDFConnection;
import org.apache.jena.update.UpdateExecution;
import org.apache.jena.update.UpdateProcessor;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every path that writes concept input goes through {@link ConceptInputValidator}, every vocabulary create, edit
 * and upload through {@link OntologyInputValidator}, and every other RDF write is listed here with its reason. A failing list means a new write path: decide how it validates concept input
 * before adding it. The paths are described in {@code docs/workflows/concept-validation-paths.html}.
 *
 * <p>These rules see calls, not their order or outcome; {@code ConceptValidationParityTest} proves that invalid
 * input is refused.
 */
class ConceptWritePathRulesTest {

    private static final JavaClasses MAIN_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.dia.ismdtoolbackend");

    /** The methods of {@link RDFConnection} that change the dataset. */
    private static final Set<String> CONNECTION_WRITES = Set.of(
            "update", "newUpdate", "load", "loadDataset", "put", "putDataset", "delete", "deleteDataset");

    // --- Concept RDF is built and edited in one place, which validates ---------

    @Test
    void conceptsAreBuiltOnlyByTheCreator() {
        assertThat(constructorsOf(type -> type.getPackageName().endsWith("utility.creator")
                && Set.of("ClassConceptWriter", "PropertyConceptWriter", "RelationshipConceptWriter")
                .contains(type.getSimpleName()))).containsExactly("ConceptCreator");
    }

    @Test
    void conceptsAreEditedOnlyByTheEditor() {
        assertThat(constructorsOf(type -> type.getPackageName().endsWith("utility.editor")
                && type.getSimpleName().endsWith("ConceptTypeEditor"))).containsExactly("ConceptEditor");
    }

    @Test
    void theCreatorAndTheEditorValidateAndOfferNothingElse() {
        assertThat(callersOf(ConceptInputValidator.class, "requireValid"))
                .containsExactlyInAnyOrder("ConceptCreator.createSingleConcept", "ConceptEditor.editConcept");
        assertThat(methodsOf(ConceptCreator.class, method -> !isPrivate(method))).containsExactly("createSingleConcept");
        // renamedIri is a stateless preview of the IRI a rename derives; it writes nothing.
        assertThat(methodsOf(ConceptEditor.class, method -> method.getModifiers().contains(JavaModifier.PUBLIC)))
                .containsExactlyInAnyOrder("editConcept", "renamedIri");
    }

    /**
     * A reference into the vocabulary's own namespace must name one of its concepts. Checked by the operations,
     * which hold the repository: the edit (form, diagram, sync) and both creates through one helper. The AI create
     * names its own concepts by ref and refuses an own-namespace IRI while preparing the request.
     */
    @Test
    void ownReferencesAreCheckedByTheEditAndTheCreates() {
        assertThat(callersOf(ConceptInputValidator.class, "requireKnownReferences")).containsExactlyInAnyOrder(
                "ConceptEditOperation.editConcept",
                "ConceptCreateOperation.requireKnownReferences");   // from createConcept and createConcepts
    }

    @Test
    void theUploadValidatesAndChecksConformance() {
        assertThat(callersOf(ConceptInputValidator.class, "validate")).containsExactly("UploadConceptGate.findInvalid");
        for (String rule : Set.of("validateUploadedDataTypes", "validateUploadedTexts")) {
            assertThat(callersOf(ConceptInputValidator.class, rule)).as(rule)
                    .containsExactly("UploadConceptGate.findInvalid");
        }
        for (String check : Set.of("findInvalid", "findNonConformant")) {
            assertThat(callersOf(UPLOAD_GATE, check)).as(check)
                    .containsExactly("OntologyUploadServiceImpl.uploadFromFile");
        }
    }

    // --- Vocabulary RDF is built and edited in one place each, which validates ---

    @Test
    void vocabulariesAreBuiltAndEditedOnlyByTheseOperations() {
        assertThat(callersOf(OntologyModelFactory.class, "create")).containsExactlyInAnyOrder(
                "OntologyCreateOperation.createOntology",
                "OntologyCreateOperation.createWithConcepts");
        assertThat(callersOf(OntologyEditor.class, "editOntology"))
                .containsExactly("OntologyEditOperation.performOntologyEdit");
    }

    /** A create builds only from what the validator passed: the factory takes nothing else. */
    @Test
    void vocabulariesAreBuiltOnlyFromValidatedInput() {
        assertThat(constructorsOf(type -> type.isEquivalentTo(ValidVocabulary.class)))
                .containsExactly("OntologyInputValidator");
        assertThat(MAIN_CLASSES.get(OntologyModelFactory.class).getMethods().stream()
                .filter(method -> method.getModifiers().contains(JavaModifier.PUBLIC))
                .map(method -> method.getName() + method.getRawParameterTypes().stream()
                        .map(JavaClass::getSimpleName).toList()))
                .containsExactly("create[ValidVocabulary]");
    }

    @Test
    void theCreatesTheEditorAndTheUploadValidateTheVocabulary() {
        assertThat(callersOf(OntologyInputValidator.class, "requireValid", OntologyCreateModel.class, String.class))
                .containsExactlyInAnyOrder("OntologyCreateOperation.createOntology",
                        "OntologyCreateOperation.createWithConcepts");
        assertThat(callersOf(OntologyInputValidator.class, "requireValid",
                OntologyEditModel.class, Resource.class, String.class))
                .containsExactly("OntologyEditor.editOntology");
        assertThat(callersOf(OntologyInputValidator.class, "validateUploaded"))
                .containsExactly("OntologyUploadServiceImpl.uploadFromFile");
        assertThat(callersOf(OntologyInputValidator.class, "checkIri"))
                .containsExactly("OntologyCreateOperation.checkIri");
        assertThat(callersOf(OntologyInputValidator.class, "iriProblems")).isEmpty();
    }

    // --- The outbox --------------------------------------------------------------

    @Test
    void rdfIsQueuedOnlyByTheseOperations() {
        assertThat(callersOf(OutboxWriter.class, "enqueueUpsert")).containsExactlyInAnyOrder(
                "ConceptCreateOperation.createOne",         // through ConceptCreator
                "ConceptEditOperation.editConcept",         // through ConceptEditor
                "NkdSnapshotEndpointServiceImpl.flush",     // NKD link delta, no concept input
                "NkdSnapshotOwnerWarmer.warmOwner");        // NKD link delta, no concept input
        assertThat(callersOf(OutboxWriter.class, "enqueueCreateGraph")).containsExactlyInAnyOrder(
                "OntologyCreateOperation.createOntology",       // vocabulary only
                "OntologyCreateOperation.createWithConcepts");  // concepts through ConceptCreator
    }

    @Test
    void outboxRowsAreFilledOnlyByTheWriter() {
        assertThat(constructorsOf(type -> type.isEquivalentTo(OutboxEntry.class))).containsExactly("OutboxWriter");
        for (String payload : Set.of("setInsertTriples", "setDeleteTriples", "setTargetIris")) {
            assertThat(classesOf(callersOf(OutboxEntry.class, payload))).as(payload).containsExactly("OutboxWriter");
        }
    }

    // --- The store -----------------------------------------------------------------

    @Test
    void theStoreIsWrittenOnlyByTheseCallers() {
        Map<String, Set<String>> allowed = Map.of(
                "applyConceptDelta", Set.of("OutboxRelay.apply"),                           // queued above
                "saveOntologyModel", Set.of("OutboxRelay.apply",                            // queued above
                        "OntologyEditOperation.saveOntologyModel"),                         // vocabulary edit and move
                "putOntologyModel", Set.of("OntologyUploadServiceImpl.uploadFromFile"),     // gated upload
                "deleteConceptsFromGraph", Set.of("OutboxRelay.apply"),                     // delete
                "deleteGraph", Set.of("OutboxRelay.apply",                                  // delete
                        "OntologyEditOperation.deleteOntologyGraph",                        // vocabulary move
                        "OntologyUploadServiceImpl.uploadFromFile"),                        // upload rollback
                "executeUpdate", Set.of("FusekiRdfMigrationTarget.update"));               // RDF migrations

        allowed.forEach((method, callers) -> assertThat(callersOf(JenaTDB2Repository.class, method)).as(method)
                .isEqualTo(callers));
    }

    /** A connection opened elsewhere may only read. */
    @Test
    void connectionsWriteOnlyInTheRepository() {
        assertThat(accesses().filter(access -> access.getTargetOwner().isAssignableTo(RDFConnection.class)
                        && CONNECTION_WRITES.contains(access.getTarget().getName()))
                .map(ConceptWritePathRulesTest::origin).collect(Collectors.toSet()))
                .containsExactlyInAnyOrder(
                        "FusekiGraphWriter.deleteConceptsFromGraph",
                        "FusekiGraphWriter.saveOntologyModel",
                        "FusekiGraphWriter.putOntologyModel",
                        "FusekiGraphWriter.applyConceptDelta",
                        "FusekiGraphWriter.deleteGraph",
                        "JenaTDB2Repository.executeUpdate");
    }

    @Test
    void everyStoreWriteIsReachedThroughTheRepository() {
        JavaClass graphWriter = MAIN_CLASSES.get("com.dia.ismdtoolbackend.repository.FusekiGraphWriter");
        assertThat(accesses().filter(access -> access.getTargetOwner().equals(graphWriter)
                        && !access.getOriginOwner().equals(graphWriter))
                .map(access -> access.getOriginOwner().getSimpleName()).collect(Collectors.toSet()))
                .containsExactly("JenaTDB2Repository");
        assertThat(MAIN_CLASSES.stream()
                .filter(type -> type.getDirectDependenciesFromSelf().stream().anyMatch(dependency ->
                        dependency.getTargetClass().isAssignableTo(UpdateExecution.class)
                                || dependency.getTargetClass().isAssignableTo(UpdateProcessor.class)))
                .map(JavaClass::getSimpleName))
                .as("no SPARQL update is executed around the connection").isEmpty();
    }

    // --------------------------------------------------------------------------------

    private static final JavaClass UPLOAD_GATE =
            MAIN_CLASSES.get("com.dia.ismdtoolbackend.service.impl.UploadConceptGate");

    private static Stream<JavaCodeUnitAccess<?>> accesses() {
        return MAIN_CLASSES.stream().flatMap(javaClass -> javaClass.getCodeUnitAccessesFromSelf().stream());
    }

    private static Set<String> constructorsOf(Predicate<JavaClass> type) {
        return MAIN_CLASSES.stream()
                .flatMap(javaClass -> Stream.concat(javaClass.getConstructorCallsFromSelf().stream(),
                        javaClass.getConstructorReferencesFromSelf().stream()))
                .filter(call -> type.test(call.getTargetOwner()) && !call.getOriginOwner().equals(call.getTargetOwner()))
                .map(call -> call.getOriginOwner().getSimpleName())
                .collect(Collectors.toSet());
    }

    private static Set<String> callersOf(Class<?> owner, String method) {
        return callersOf(MAIN_CLASSES.get(owner), method);
    }

    /** Callers of the one overload of {@code method} that takes {@code parameters}. */
    private static Set<String> callersOf(Class<?> owner, String method, Class<?>... parameters) {
        List<String> wanted = Arrays.stream(parameters).map(Class::getName).toList();
        assertThat(MAIN_CLASSES.get(owner).getMethods()).as(owner.getSimpleName() + "." + method + wanted)
                .anyMatch(m -> m.getName().equals(method) && parameterNames(m).equals(wanted));
        return accesses()
                .filter(access -> access.getTargetOwner().isEquivalentTo(owner)
                        && access.getTarget().getName().equals(method)
                        && access.getTarget().getRawParameterTypes().stream().map(JavaClass::getName).toList()
                        .equals(wanted)
                        && !access.getOriginOwner().isEquivalentTo(owner))
                .map(ConceptWritePathRulesTest::origin)
                .collect(Collectors.toSet());
    }

    private static List<String> parameterNames(JavaCodeUnit method) {
        return method.getRawParameterTypes().stream().map(JavaClass::getName).toList();
    }

    /** {@code Class.method} of every caller outside the class; a lambda or method reference counts too. */
    private static Set<String> callersOf(JavaClass owner, String method) {
        assertThat(owner.getAllMethods()).as(owner.getSimpleName()).anyMatch(m -> m.getName().equals(method));
        return accesses()
                .filter(access -> access.getTargetOwner().equals(owner) && access.getTarget().getName().equals(method)
                        && !access.getOriginOwner().equals(owner))
                .map(ConceptWritePathRulesTest::origin)
                .collect(Collectors.toSet());
    }

    private static String origin(JavaCodeUnitAccess<?> access) {
        return access.getOriginOwner().getSimpleName() + "." + access.getOrigin().getName();
    }

    private static Set<String> classesOf(Set<String> callers) {
        return callers.stream().map(caller -> caller.substring(0, caller.indexOf('.'))).collect(Collectors.toSet());
    }

    private static Set<String> methodsOf(Class<?> owner, Predicate<JavaCodeUnit> filter) {
        return MAIN_CLASSES.get(owner).getMethods().stream().filter(filter)
                .map(JavaCodeUnit::getName).collect(Collectors.toSet());
    }

    private static boolean isPrivate(JavaCodeUnit method) {
        return method.getModifiers().contains(JavaModifier.PRIVATE);
    }
}
