package com.dia.ismdtoolbackend.utility.validation;

import com.dia.ismdtoolbackend.exception.OntologyInputException;
import com.dia.ismdtoolbackend.exception.OntologyValidationException;
import com.dia.ismdtoolbackend.models.DescriptionModel;
import com.dia.ismdtoolbackend.models.NameModel;
import com.dia.ismdtoolbackend.models.OntologyCreateModel;
import com.dia.ismdtoolbackend.models.OntologyEditModel;
import com.dia.ismdtoolbackend.utility.RdfLangValues;
import com.dia.ismdtoolbackend.utility.UtilityMethods;
import com.dia.ismdtoolbackend.utility.security.SparqlIriValidator;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.SKOS;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static com.dia.ismdtoolbackend.constants.ExportConstants.Common.DEFAULT_LANG;

/**
 * The single validation rule set for a vocabulary. A create builds only from the {@link ValidVocabulary} that
 * {@code requireValid} returns and {@code OntologyEditor} calls {@code requireValid} itself, so no create or edit can
 * skip it; the upload calls {@link #validateUploaded}. Every problem is reported in one 400.
 */
public final class OntologyInputValidator {

    public static final String NAME_REQUIRED = "Název slovníku je povinný.";
    public static final String NAME_CZECH = "Název slovníku musí obsahovat českou variantu (cs).";
    public static final String DESCRIPTION_CZECH = "Popis slovníku musí obsahovat českou variantu (cs).";

    /** The Turtle {@code LANGTAG} production; a blank tag stands for Czech. */
    private static final Pattern LANGUAGE_TAG = Pattern.compile("[a-zA-Z]{1,8}(-[a-zA-Z0-9]{1,8})*");

    /** An https IRI with a host and a path, without a query or a fragment. */
    private static final Pattern VOCABULARY_IRI = Pattern.compile("https://[^/?#]+/[^?#]+");

    private OntologyInputValidator() {
    }

    /**
     * @return the payload and its IRI, which the factory builds from
     * @throws OntologyValidationException when the create payload or the IRI made from it breaks a rule
     */
    public static ValidVocabulary requireValid(OntologyCreateModel createModel, String iri) {
        if (createModel == null) {
            throw new OntologyInputException("Data pro vytvoření slovníku jsou prázdná");
        }
        List<String> problems = new ArrayList<>(nameProblems(createModel.getNameModel()));
        // The IRI is made from the name, so it is judged only when the name passed.
        if (problems.isEmpty()) {
            problems.addAll(iriProblems(iri));
        }
        Map<String, String> description = descriptionOf(createModel.getDescriptionModel());
        problems.addAll(tagProblems(description));
        checkDescription(description, problems);
        reject(problems);
        return new ValidVocabulary(iri, createModel);
    }

    /**
     * Labels are judged as they will be stored: the payload may carry only some languages. The stored IRI is not
     * judged again; {@code newIri} is, when the edit moves the vocabulary.
     *
     * @throws OntologyValidationException when the edit breaks a rule
     */
    public static void requireValid(OntologyEditModel editModel, Resource stored, String newIri) {
        if (editModel == null) {
            throw new OntologyInputException("Data pro úpravu slovníku jsou prázdná");
        }
        List<String> problems = new ArrayList<>();
        Map<String, String> name = editModel.getNameModel() == null ? null : editModel.getNameModel().getName();
        if (name != null) {
            problems.addAll(tagProblems(name));
            problems.addAll(usableNameProblems(name));
            checkName(RdfLangValues.mergeByLanguage(RdfLangValues.byLanguage(stored, SKOS.prefLabel), name), false, problems);
        }
        Map<String, String> description = descriptionOf(editModel.getDescriptionModel());
        if (!description.isEmpty()) {
            problems.addAll(tagProblems(description));
            checkDescription(RdfLangValues.mergeByLanguage(
                    RdfLangValues.byLanguage(stored, DCTerms.description), description), problems);
        }
        if (!stored.getURI().equals(newIri)) {
            problems.addAll(iriProblems(newIri));
        }
        reject(problems);
    }

    /**
     * The IRI check, by the create's rules: the name first, then the IRI made from it.
     *
     * @return whether {@code iri} can name a vocabulary
     * @throws OntologyValidationException when the name breaks a rule
     */
    public static boolean checkIri(NameModel nameModel, String iri) {
        reject(nameProblems(nameModel));
        return iriProblems(iri).isEmpty();
    }

    /**
     * The vocabulary of an uploaded file: one vocabulary, an IRI that passes, a usable Czech name, Czech wherever a
     * description is given. A parsed file holds only valid language tags.
     *
     * @throws OntologyValidationException when the file breaks a rule; nothing of it is stored then
     */
    public static void validateUploaded(Model model, String graphName) {
        List<String> problems = new ArrayList<>();
        TreeSet<String> vocabularies = new TreeSet<>();
        for (Resource type : List.of(OWL2.Ontology, SKOS.ConceptScheme)) {
            model.listResourcesWithProperty(RDF.type, type).filterKeep(Resource::isURIResource)
                    .forEachRemaining(vocabulary -> vocabularies.add(vocabulary.getURI()));
        }
        if (vocabularies.size() > 1) {
            problems.add("Soubor obsahuje více slovníků (" + String.join(", ", vocabularies)
                    + "). Nahrajte každý slovník zvlášť.");
        }
        problems.addAll(iriProblems(graphName));
        Resource vocabulary = model.getResource(graphName);
        Map<String, String> name = RdfLangValues.byLanguage(vocabulary, SKOS.prefLabel);
        problems.addAll(usableNameProblems(name));
        checkName(name, false, problems);
        checkDescription(RdfLangValues.byLanguage(vocabulary, DCTerms.description), problems);
        reject(problems);
    }

    /** Why {@code iri} cannot name a vocabulary; empty when it can. */
    static List<String> iriProblems(String iri) {
        if (iri == null || !UtilityMethods.isValidIRI(iri) || !SparqlIriValidator.isSafeHttpIri(iri)) {
            return List.of("Neplatné IRI slovníku: " + iri + ".");
        }
        if (!iri.startsWith("https://")) {
            return List.of("IRI slovníku musí začínat https://: " + iri + ".");
        }
        if (iri.contains("?") || iri.contains("#")) {
            return List.of("IRI slovníku nesmí obsahovat ? ani #: " + iri + ".");
        }
        if (!VOCABULARY_IRI.matcher(iri).matches()) {
            return List.of("IRI slovníku musí mít za doménou cestu: " + iri + ".");
        }
        return StoredLengthRule.vocabularyIriProblem(iri).map(List::of).orElse(List.of());
    }

    private static List<String> nameProblems(NameModel nameModel) {
        Map<String, String> name = nameModel == null || nameModel.getName() == null ? Map.of() : nameModel.getName();
        List<String> problems = new ArrayList<>(tagProblems(name));
        problems.addAll(usableNameProblems(name));
        checkName(RdfLangValues.mergeByLanguage(Map.of(), name), !name.isEmpty(), problems);
        return problems;
    }

    /** @param sent whether any name value was sent, so a missing Czech one is what to report */
    private static void checkName(Map<String, String> name, boolean sent, List<String> problems) {
        if (isBlank(name.get(DEFAULT_LANG))) {
            problems.add(sent || !name.isEmpty() ? NAME_CZECH : NAME_REQUIRED);
        }
    }

    private static void checkDescription(Map<String, String> description, List<String> problems) {
        if (description.values().stream().anyMatch(value -> !isBlank(value)) && isBlank(description.get(DEFAULT_LANG))) {
            problems.add(DESCRIPTION_CZECH);
        }
    }

    private static List<String> usableNameProblems(Map<String, String> name) {
        List<String> unusable = UsableNameRule.unusable(name);
        return unusable.isEmpty() ? List.of()
                : List.of("Neplatný název slovníku " + unusable + ": " + UsableNameRule.REASON + ".");
    }

    private static List<String> tagProblems(Map<String, String> values) {
        return values.keySet().stream()
                .filter(tag -> !isBlank(tag) && !LANGUAGE_TAG.matcher(tag.trim()).matches())
                .map(tag -> "Neplatný jazykový tag „" + tag + "“.")
                .toList();
    }

    private static Map<String, String> descriptionOf(DescriptionModel descriptionModel) {
        return Optional.ofNullable(descriptionModel).map(DescriptionModel::getDescription).orElse(Map.of());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void reject(List<String> problems) {
        if (!problems.isEmpty()) {
            throw new OntologyValidationException(String.join(" ", problems));
        }
    }
}
