package com.dia.ismdtoolbackend.repository;

import com.dia.ismdtoolbackend.utility.security.SparqlIriValidator;
import com.dia.ismdtoolbackend.utility.sparql.FusekiSparqlExecutor;
import org.apache.jena.query.ParameterizedSparqlString;
import org.apache.jena.query.QueryExecution;
import org.apache.jena.query.QuerySolution;
import org.apache.jena.query.ResultSet;
import org.apache.jena.rdf.model.RDFNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Reads of what names an IRI across graphs. Reached through {@link JenaTDB2Repository}. */
final class FusekiReferenceQueries {

    private final FusekiSparqlExecutor executor;

    FusekiReferenceQueries(FusekiSparqlExecutor executor) {
        this.executor = executor;
    }

    /** Triples in graphs other than {@code excludedGraphs} that name one of {@code iris} as object, at most {@code limit}. */
    public List<IriReference> findReferencesFromOtherGraphs(Collection<String> iris, Collection<String> excludedGraphs,
                                                          int limit) {
        List<String> safe = iris.stream().filter(SparqlIriValidator::isSafeHttpIri).distinct().toList();
        if (safe.isEmpty()) {
            return List.of();
        }
        return executor.execute(
                "finding references to " + safe.size() + " IRI(s) from other graphs",
                "Failed to find references from other graphs in Fuseki",
                conn -> {
                    ParameterizedSparqlString pss = new ParameterizedSparqlString();
                    pss.append("SELECT DISTINCT ?g ?s ?o WHERE { VALUES ?o { ");
                    safe.forEach(iri -> {
                        pss.appendIri(iri);
                        pss.append(" ");
                    });
                    pss.append("} GRAPH ?g { ?s ?p ?o } ");
                    List<String> excluded = excludedGraphs.stream().filter(SparqlIriValidator::isSafeHttpIri).toList();
                    if (!excluded.isEmpty()) {
                        pss.append("FILTER(?g NOT IN (");
                        for (int i = 0; i < excluded.size(); i++) {
                            pss.append(i == 0 ? "" : ", ");
                            pss.appendIri(excluded.get(i));
                        }
                        pss.append(")) ");
                    }
                    pss.append("} LIMIT " + limit);
                    List<IriReference> references = new ArrayList<>();
                    try (QueryExecution qExec = conn.query(pss.asQuery())) {
                        ResultSet rs = qExec.execSelect();
                        while (rs.hasNext()) {
                            QuerySolution row = rs.next();
                            RDFNode subject = row.get("s");
                            references.add(new IriReference(row.getResource("g").getURI(),
                                    subject.isURIResource() ? subject.asResource().getURI() : "_:blank",
                                    row.getResource("o").getURI()));
                        }
                    }
                    return references;
                });
    }
}
