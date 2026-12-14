package com.dia.ismdtoolbackend.utility.creator;

import com.dia.ismdtoolbackend.utility.URIGenerator;
import org.apache.jena.rdf.model.Model;

/** The working model and IRI generator of one concept build. */
record ConceptBuildContext(Model ontModel, URIGenerator uriGenerator) {
}
