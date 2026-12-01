package com.dia.ismdtoolbackend.utility.editor;

import com.dia.ismdtoolbackend.ofn.OfnIris;
import com.dia.ismdtoolbackend.utility.sparql.SparqlSolutions;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.RDF;

import java.util.List;
import java.util.Set;

import static com.dia.ismdtoolbackend.constants.VocabularyConstants.*;
import static com.dia.ismdtoolbackend.utility.editor.RdfLangValues.removeAllByPredicate;

/** Edits the code list a class concept takes its instances from. */
class ConceptCodeListUpdater {

    /**
     * Rewrites the code-list structure: the číselník is a named subject carrying its type and
     * its NKOD dataset. Class concepts only.
     *
     * <p>Several classes of the vocabulary may link to one číselník: its own statements go with the last link,
     * and it has a single dataset, so a new dataset replaces the old one for all of them.
     */
    void updateCodeListDataset(Resource newConcept, String newCodeListIri, String newDatasetUrl,
                                         Resource oldConcept, Model model,
                                         Set<Statement> toRemove, Set<Statement> toAdd) {
        if (newCodeListIri == null && newDatasetUrl == null) return;

        Property link = model.createProperty(OFN_NAMESPACE + MA_INSTANCE_DEFINOVANE_CISELNIKEM);
        Property datasetProperty = model.createProperty(
                OFN_NAMESPACE_LEGAL + MA_V_NKOD_ZASTRESUJICI_DATOVOU_SADU);
        Resource codeListType = model.createResource(OFN_NAMESPACE_LEGAL + CISELNIK);

        // Both IRIs are present together or not at all —
        // ConceptInputValidator rejects the one-sided cases before this runs.
        Resource newCodeList = newCodeListIri != null && !newCodeListIri.trim().isEmpty()
                && newDatasetUrl != null && !newDatasetUrl.trim().isEmpty()
                ? model.createResource(newCodeListIri.trim())
                : null;

        boolean alreadyLinked = newCodeList != null && oldConcept.hasProperty(link, newCodeList);
        for (Statement oldLink : oldConcept.listProperties(link).toList()) {
            if (oldLink.getObject().isResource()) {
                Resource codeList = oldLink.getResource();
                if (!codeList.equals(newCodeList) && !isLinkedByAnother(codeList, link, oldConcept, newConcept)) {
                    removeCodeList(codeList, codeListType, datasetProperty, toRemove);
                }
            }
        }
        removeAllByPredicate(oldConcept, link, toRemove, toAdd);
        // a rename has staged the old link under the new IRI
        removeAllByPredicate(newConcept, link, toRemove, toAdd);

        if (newCodeList != null) {
            writeCodeList(newCodeList, List.of(
                    model.createStatement(newCodeList, RDF.type, codeListType),
                    model.createStatement(newCodeList, datasetProperty,
                            model.createResource(SparqlSolutions.toRawUtf8(newDatasetUrl.trim())))),
                    datasetProperty, alreadyLinked, toRemove, toAdd);
            toAdd.add(model.createStatement(newConcept, link, newCodeList));
        }
    }

    /**
     * An already linked číselník gets only what it lacks, so an unchanged save stages nothing. A newly linked one
     * gets every statement, stored or not: its last other link may go, and it with it, before this edit is applied.
     */
    private static void writeCodeList(Resource codeList, List<Statement> statements, Property datasetProperty,
                                      boolean alreadyLinked, Set<Statement> toRemove, Set<Statement> toAdd) {
        for (Statement dataset : codeList.listProperties(datasetProperty).toList()) {
            if (!statements.contains(dataset)) {
                toRemove.add(dataset);
            }
        }
        for (Statement statement : statements) {
            if (!alreadyLinked || !codeList.getModel().contains(statement)) {
                toAdd.add(statement);
            }
        }
    }

    private static boolean isLinkedByAnother(Resource codeList, Property link,
                                             Resource oldConcept, Resource newConcept) {
        return codeList.getModel().listSubjectsWithProperty(link, codeList).toList().stream()
                .anyMatch(subject -> !subject.equals(oldConcept) && !subject.equals(newConcept));
    }

    /** Drops all the číselník's statements; of one that is also a concept only those that make it a číselník. */
    private static void removeCodeList(Resource codeList, Resource codeListType, Property datasetProperty,
                                       Set<Statement> toRemove) {
        boolean isConcept = codeList.listProperties(RDF.type).toList().stream()
                .anyMatch(type -> type.getObject().isURIResource()
                        && OfnIris.OWL_KINDS.contains(type.getResource().getURI()));
        for (Statement statement : codeList.listProperties().toList()) {
            boolean ofCodeList = statement.getPredicate().equals(datasetProperty)
                    || statement.getPredicate().equals(RDF.type) && statement.getObject().equals(codeListType);
            if (!isConcept || ofCodeList) {
                toRemove.add(statement);
            }
        }
    }
}
