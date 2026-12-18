package com.dia.ismdtoolbackend.utility.validation;

import com.dia.ismdtoolbackend.constants.ExportConstants;
import com.dia.ismdtoolbackend.enums.ConceptType;
import com.dia.ismdtoolbackend.enums.PropertyDataType;
import com.dia.ismdtoolbackend.exception.ConceptValidationException;
import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.models.concept.ClassConceptModel;
import com.dia.ismdtoolbackend.models.concept.ConceptCreateModel;
import com.dia.ismdtoolbackend.models.concept.ConceptEditModel;
import com.dia.ismdtoolbackend.models.concept.ConceptValidationUtil;
import com.dia.ismdtoolbackend.models.concept.DigitalObjectModel;
import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.utility.eli.EsbirkaEliParser;
import com.dia.ismdtoolbackend.utility.security.SparqlIriValidator;
import com.dia.ismdtoolbackend.utility.RdfLangValues;
import com.dia.ismdtoolbackend.utility.UtilityMethods;
import com.dia.ismdtoolbackend.utility.sparql.SparqlSolutions;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The single pre-flight validation rule set for a concept payload. {@code ConceptCreator} and
 * {@code ConceptEditor} call {@code requireValid}, so no create or edit can skip it; upload validates the
 * values it read ({@link #validate(ConceptInputView)}).
 *
 * <p>Runs BEFORE any model mutation and collects every offending input, so the whole
 * request can be rejected atomically (HTTP 400) with one message listing all problems
 * — rather than throwing on the first offender or silently dropping values.
 *
 * <p>ELI validation is structural only: the host is canonicalized and checked against
 * the canonical e-Sbírka prefix. e-Sbírka is never contacted, so a syntactically valid
 * IRI naming a law that does not exist is accepted; labels resolve lazily at read time.
 *
 * <p>A {@code null} field means "not provided" and a blank string / empty list means
 * "clear" — neither is an error. Only a genuinely malformed value is reported.
 *
 * <p>Plain class (not a Spring bean) so it is not replaced by a Mockito mock under
 * {@code @InjectMocks ConceptEditor}.
 */
public final class ConceptInputValidator {

    /** A single rejected input: which field, the offending value, and why. */
    public record InvalidInput(String field, String value, String reason) {
        @Override
        public String toString() {
            // A rule over several fields has no single offending value; its reason stands alone.
            return value == null ? reason : field + "='" + value + "' (" + reason + ")";
        }
    }

    public static final String REASON_ELI = "není kanonické e-Sbírka ELI IRI";
    public static final String REASON_AGENDA = "neplatný kód agendy";
    public static final String REASON_AIS = "neplatný kód AIS";
    public static final String REASON_URL = "URL je prázdné nebo neplatné";
    public static final String REASON_IRI = "neplatné IRI";

    public static final String REASON_DATA_TYPE = "neznámý datový typ";

    public static final String REASON_TYPE = "typ pojmu nelze změnit, uložený typ je ";

    private static final String CS = ExportConstants.Common.DEFAULT_LANG;

    private static final Map<ConceptType, Resource> KIND_BY_TYPE = Map.of(
            ConceptType.TRIDA, OWL2.Class,
            ConceptType.VLASTNOST, OWL2.DatatypeProperty,
            ConceptType.VZTAH, OWL2.ObjectProperty);

    private ConceptInputValidator() {
    }

    /** @throws ConceptValidationException when the create payload breaks a rule, naming every problem */
    public static void requireValid(ConceptCreateModel createModel) {
        if (createModel == null) {
            throw new OntologyInputException("Data pro vytvoření pojmu jsou prázdná");
        }
        String name = orEmpty(createModel.getNameModel() == null ? null : createModel.getNameModel().getName()).get(CS);
        reject("Neplatné hodnoty při vytváření pojmu" + (isBlank(name) ? "" : " „" + name.trim() + "“"),
                validate(createModel));
    }

    /** @throws ConceptValidationException when the edit of {@code storedConcept} breaks a rule, naming every problem */
    public static void requireValid(ConceptEditModel editModel, Resource storedConcept) {
        reject("Neplatné hodnoty v úpravě pojmu", validate(editModel, storedConcept));
    }

    /**
     * The rule across the concepts of one request: a číselník has one dataset within a vocabulary.
     *
     * @throws ConceptValidationException when two classes name the same číselník with different datasets
     */
    public static void requireOneDatasetPerCodeList(Collection<? extends ConceptCreateModel> concepts) {
        record CodeList(String graph, String iri) {}
        Map<CodeList, String> datasets = new HashMap<>();
        for (ConceptCreateModel concept : concepts) {
            if (!(concept instanceof ClassConceptModel c)
                    || isBlank(c.getCodeListIri()) || isBlank(c.getCodeListDataset())) {
                continue;
            }
            CodeList codeList = new CodeList(c.getOntologyGraphName(), c.getCodeListIri().trim());
            String dataset = SparqlSolutions.toRawUtf8(c.getCodeListDataset().trim());
            String other = datasets.putIfAbsent(codeList, dataset);
            if (other != null && !other.equals(dataset)) {
                throw new ConceptValidationException("Číselník " + codeList.iri()
                        + " má v požadavku více datových sad: " + other + ", " + dataset);
            }
        }
    }

    public static final String REASON_UNKNOWN_CONCEPT = "pojem v tomto slovníku neexistuje";

    /** Which of the given IRIs name a concept of the vocabulary; asked once per check. */
    @FunctionalInterface
    public interface VocabularyConcepts {
        Set<String> existing(Collection<String> conceptIris);
    }

    /**
     * A reference the input adds into its vocabulary's own namespace must name a concept of that vocabulary: a
     * deleted or never-created one would be stored as a dangling triple. References into another vocabulary, NKD
     * or an external namespace are not checked, nor are those the stored concept already holds — an upload may
     * keep the RDF of a concept it rejected, and a full-snapshot edit resends what it found.
     *
     * @param inputs            the request's concepts, checked together so they may refer to each other
     * @param alreadyReferenced the IRIs the stored concept already points at; empty for a create
     * @throws ConceptValidationException naming every unknown reference
     */
    public static void requireKnownReferences(Collection<ConceptInputView> inputs, Set<String> alreadyReferenced,
                                              String vocabularyIri, VocabularyConcepts concepts) {
        reject("Neplatné odkazy na pojmy", unknownReferences(inputs, alreadyReferenced, vocabularyIri, concepts));
    }

    static List<InvalidInput> unknownReferences(Collection<ConceptInputView> inputs, Set<String> alreadyReferenced,
                                                String vocabularyIri, VocabularyConcepts concepts) {
        List<Map.Entry<String, String>> candidates = new ArrayList<>();
        for (ConceptInputView input : inputs) {
            if (input == null) {
                continue;
            }
            if (input.references() != null) {
                input.references().forEach((field, values) -> addOwn(candidates, field, values, vocabularyIri));
            }
            addOwn(candidates, "exactMatch", input.exactMatch(), vocabularyIri);
        }
        candidates.removeIf(candidate -> alreadyReferenced.contains(candidate.getValue()));
        if (candidates.isEmpty()) {
            return List.of();
        }
        Set<String> existing = concepts.existing(candidates.stream().map(Map.Entry::getValue).distinct().toList());
        return candidates.stream()
                .filter(candidate -> !existing.contains(candidate.getValue()))
                .distinct()
                .map(candidate -> new InvalidInput(candidate.getKey(), candidate.getValue(), REASON_UNKNOWN_CONCEPT))
                .toList();
    }

    private static void addOwn(List<Map.Entry<String, String>> candidates, String field, List<String> values,
                               String vocabularyIri) {
        if (values == null) return;
        for (String value : values) {
            if (value != null && OfnIris.isOwnedBy(value.trim(), vocabularyIri)) {
                candidates.add(Map.entry(field, value.trim()));
            }
        }
    }

    /** The IRIs a stored concept points at, by any predicate: what an edit does not add. */
    public static Set<String> referencedBy(Resource storedConcept) {
        Set<String> iris = new java.util.HashSet<>();
        storedConcept.listProperties().forEachRemaining(statement -> {
            if (statement.getObject().isURIResource()) {
                iris.add(statement.getObject().asResource().getURI());
            }
        });
        return iris;
    }

    /** The problems of a list as one line, for an exception message. */
    public static String join(List<InvalidInput> problems) {
        return problems.stream().map(InvalidInput::toString).collect(Collectors.joining("; "));
    }

    private static void reject(String intro, List<InvalidInput> problems) {
        if (!problems.isEmpty()) {
            throw new ConceptValidationException(intro, join(problems));
        }
    }

    static List<InvalidInput> validate(ConceptCreateModel createModel) {
        List<InvalidInput> problems = new ArrayList<>(validateLabels(createModel));
        problems.addAll(validate(ConceptInputView.of(createModel)));
        return problems;
    }

    /**
     * Validates an edit payload against the stored concept: the payload type selects the editor and with it
     * the fields that can be written, so it must be the stored concept's type.
     */
    static List<InvalidInput> validate(ConceptEditModel editModel, Resource storedConcept) {
        List<InvalidInput> problems = new ArrayList<>();
        validateType(editModel, storedConcept, problems);
        validateEditedLabels(editModel, storedConcept, problems);
        problems.addAll(validate(ConceptInputView.of(editModel)));
        return problems;
    }

    /** The label rules of a create: a Czech name, and Czech wherever a description or definition is given. */
    public static List<InvalidInput> validateLabels(ConceptCreateModel m) {
        List<InvalidInput> problems = new ArrayList<>();
        checkName(orEmpty(m.getNameModel() == null ? null : m.getNameModel().getName()), problems);
        checkOptional("descriptionModel", "Popis", orEmpty(m.getDescriptionModel() == null
                ? null : m.getDescriptionModel().getDescription()), problems);
        checkOptional("definitionModel", "Definice", orEmpty(m.getDefinitionModel() == null
                ? null : m.getDefinitionModel().getDefinition()), problems);
        return problems;
    }

    /**
     * The text rules for an uploaded concept: Czech wherever a description or definition is given. Its name is
     * the OFN schema's to check.
     */
    public static List<InvalidInput> validateUploadedTexts(Resource concept) {
        List<InvalidInput> problems = new ArrayList<>();
        checkOptional("descriptionModel", "Popis", RdfLangValues.byLanguage(concept, DCTerms.description), problems);
        checkOptional("definitionModel", "Definice", RdfLangValues.byLanguage(concept, SKOS.definition), problems);
        return problems;
    }

    /** Labels are judged as they will be stored: the payload may carry only some languages. */
    private static void validateEditedLabels(ConceptEditModel m, Resource stored, List<InvalidInput> problems) {
        Map<String, String> name = m.getNameModel() == null ? null : m.getNameModel().getName();
        if (name != null) {
            checkName(merged(stored, SKOS.prefLabel, name), problems);
        }
        Map<String, String> description = m.getDescriptionModel() == null
                ? null : m.getDescriptionModel().getDescription();
        if (hasEntries(description)) {
            checkOptional("descriptionModel", "Popis", merged(stored, DCTerms.description, description), problems);
        }
        Map<String, String> definition = m.getDefinitionModel() == null ? null : m.getDefinitionModel().getDefinition();
        if (hasEntries(definition)) {
            checkOptional("definitionModel", "Definice", merged(stored, SKOS.definition, definition), problems);
        }
    }

    /** An empty map clears a description or a definition. */
    private static boolean hasEntries(Map<String, String> values) {
        return values != null && !values.isEmpty();
    }

    /** The values the edit will store; a value with a blank language tag is stored as Czech. */
    private static Map<String, String> merged(Resource stored, Property property, Map<String, String> incoming) {
        return RdfLangValues.mergeByLanguage(RdfLangValues.byLanguage(stored, property), incoming);
    }

    private static void checkName(Map<String, String> name, List<InvalidInput> problems) {
        if (name.isEmpty()) {
            problems.add(new InvalidInput("nameModel", null, "Název pojmu je povinný."));
        } else if (isBlank(name.get(CS))) {
            problems.add(new InvalidInput("nameModel", null, "Název pojmu musí obsahovat českou variantu (cs)."));
        }
    }

    private static void checkOptional(String field, String noun, Map<String, String> values,
                                      List<InvalidInput> problems) {
        if (values.values().stream().anyMatch(v -> !isBlank(v)) && isBlank(values.get(CS))) {
            problems.add(new InvalidInput(field, null,
                    noun + " pojmu musí obsahovat českou variantu (cs)."));
        }
    }

    private static Map<String, String> orEmpty(Map<String, String> values) {
        return values == null ? Map.of() : values;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * A concept with no OWL kind, or with several, is left to the OFN write gate, which refuses it
     * whatever the payload says.
     */
    private static void validateType(ConceptEditModel editModel, Resource storedConcept,
                                     List<InvalidInput> problems) {
        Set<ConceptType> stored = EnumSet.noneOf(ConceptType.class);
        KIND_BY_TYPE.forEach((type, kind) -> {
            if (storedConcept.hasProperty(RDF.type, kind)) stored.add(type);
        });
        ConceptType requested = editModel.getConceptTypeEnum();
        if (stored.size() == 1 && !stored.contains(requested)) {
            problems.add(new InvalidInput("conceptType", String.valueOf(requested),
                    REASON_TYPE + stored.iterator().next()));
        }
    }

    /** Validates the flattened field surface shared by both verbs. */
    public static List<InvalidInput> validate(ConceptInputView v) {
        List<InvalidInput> problems = new ArrayList<>();
        if (v == null) {
            return problems;
        }

        UsableNameRule.unusable(v.names())
                .forEach(name -> problems.add(new InvalidInput("nameModel", name, UsableNameRule.REASON)));

        validateEliList("definingLegalSource", v.definingLegalSource(), problems);
        validateEliList("relatedLegalSource", v.relatedLegalSource(), problems);
        validateEliList("privacyProvisions", v.privacyProvisions(), problems);

        validateNonLegalList("definingNonLegalSource", v.definingNonLegalSource(), problems);
        validateNonLegalList("relatedNonLegalSource", v.relatedNonLegalSource(), problems);

        validateIris("exactMatch", v.exactMatch(), problems);
        if (v.references() != null) {
            v.references().forEach((field, values) -> validateIris(field, values, problems));
        }

        validateDataType(v.dataType(), problems);
        validateAgenda(v.agendaCode(), problems);
        validateAis(v.agendaSystemCode(), problems);

        validateDomainRules(v, problems);

        return problems;
    }

    /**
     * Runs the {@link ConceptValidationUtil} domain rules (privacy/public conflict,
     * NKOD code-list URL, governance-value allowlist) and folds any violation into the
     * collected problems, so the request is rejected atomically with one 400 rather
     * than throwing per-rule.
     */
    private static void validateDomainRules(ConceptInputView v, List<InvalidInput> problems) {
        record Check(String field, Runnable rule) {}

        // The code-list rules are no-ops for property/relationship, whose view carries
        // null code-list fields — only Třída has a číselník.
        List<Check> checks = List.of(
                new Check("isPublic", () -> ConceptValidationUtil.validatePrivacyPublicConflict(
                        v.privacyProvisions(), v.isPublic(), v.entityName(), v.genderSuffix())),
                new Check("codeListDataset", () -> ConceptValidationUtil.validateCodeListDataset(v.codeListDataset())),
                new Check("codeListIri", () -> ConceptValidationUtil.validateCodeListIri(v.codeListIri())),
                new Check("codeListIri", () -> ConceptValidationUtil.validateCodeListCompleteness(
                        v.codeListIri(), v.codeListDataset())),
                new Check("governance", () -> ConceptValidationUtil.validateGovernanceFields(
                        v.sharingMethod(), v.acquisitionMethod(), v.contentType()))
        );

        for (Check check : checks) {
            try {
                check.rule().run();
            } catch (RuntimeException e) {
                problems.add(new InvalidInput(check.field(), null, e.getMessage()));
            }
        }
    }

    /**
     * The value is canonicalized before the check ({@link EsbirkaEliParser#canonicalizeHost}): any host,
     * or none, is accepted for an {@code /eli/cz/…} reference, which is stored canonically downstream.
     */
    private static void validateEliList(String field, List<String> values, List<InvalidInput> problems) {
        if (values == null) return;
        for (String v : values) {
            if (v == null || v.trim().isEmpty()) continue;   // blank entry = ignored, not invalid
            String trimmed = v.trim();
            String canonical = EsbirkaEliParser.canonicalizeHost(trimmed);
            if (!SparqlIriValidator.isEsbirkaEliIri(canonical)) {
                problems.add(new InvalidInput(field, trimmed, REASON_ELI));
            }
        }
    }

    private static void validateNonLegalList(String field, List<DigitalObjectModel> values,
                                             List<InvalidInput> problems) {
        if (values == null) return;
        for (DigitalObjectModel d : values) {
            String url = d == null ? null : d.getUrl();
            if (url == null || url.trim().isEmpty() || !UtilityMethods.isValidUrl(url.trim())) {
                problems.add(new InvalidInput(field, url, REASON_URL));
            }
        }
    }

    /**
     * A concept reference must be an IRI that is also safe inside a SPARQL {@code <...>} token. Text that
     * is not one is rejected; it is never turned into an IRI.
     */
    private static void validateIris(String field, List<String> values, List<InvalidInput> problems) {
        if (values == null) return;
        for (String v : values) {
            if (v == null || v.trim().isEmpty()) continue;   // blank entry = ignored
            String trimmed = v.trim();
            if (!UtilityMethods.isValidIRI(trimmed) || !SparqlIriValidator.isSafeHttpIri(trimmed)) {
                problems.add(new InvalidInput(field, trimmed, REASON_IRI));
            }
        }
    }

    private static void validateDataType(String dataType, List<InvalidInput> problems) {
        if (isBlank(dataType)) return;   // blank = rdfs:Literal
        if (PropertyDataType.fromValue(dataType).isEmpty()) {
            problems.add(new InvalidInput("dataType", dataType.trim(), REASON_DATA_TYPE));
        }
    }

    /**
     * The datatype rule for an uploaded Vlastnost: every {@code rdfs:range} it has must be the IRI of a supported
     * datatype, since an upload is stored as it is. A missing range is left to the completeness check.
     */
    public static List<InvalidInput> validateUploadedDataTypes(Resource vlastnost) {
        List<InvalidInput> problems = new ArrayList<>();
        vlastnost.listProperties(RDFS.range).forEachRemaining(statement -> {
            RDFNode range = statement.getObject();
            if (!range.isURIResource() || !PropertyDataType.isSupportedIri(range.asResource().getURI())) {
                problems.add(new InvalidInput("dataType", range.toString(), REASON_DATA_TYPE));
            }
        });
        return problems;
    }

    private static void validateAgenda(String agendaCode, List<InvalidInput> problems) {
        if (agendaCode == null || agendaCode.trim().isEmpty()) return;   // blank = clear
        if (!UtilityMethods.isValidAgendaValue(agendaCode)) {
            problems.add(new InvalidInput("agendaCode", agendaCode, REASON_AGENDA));
        }
    }

    private static void validateAis(String aisCode, List<InvalidInput> problems) {
        if (aisCode == null || aisCode.trim().isEmpty()) return;   // blank = clear
        if (!UtilityMethods.isValidAISValue(aisCode)) {
            problems.add(new InvalidInput("agendaSystemCode", aisCode, REASON_AIS));
        }
    }
}
