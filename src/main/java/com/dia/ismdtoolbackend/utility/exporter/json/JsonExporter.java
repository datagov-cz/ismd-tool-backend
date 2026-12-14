package com.dia.ismdtoolbackend.utility.exporter.json;

import com.dia.ismdtoolbackend.exception.JsonExportException;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.*;

@Slf4j
public class JsonExporter {

    private final ModelAnalyzer modelAnalyzer;
    private final ConceptJsonMapper conceptJsonMapper;
    private final JsonFormatter jsonFormatter;

    public JsonExporter(ModelAnalyzer modelAnalyzer, ConceptJsonMapper conceptJsonMapper, JsonFormatter jsonFormatter) {
        this.modelAnalyzer = modelAnalyzer;
        this.conceptJsonMapper = conceptJsonMapper;
        this.jsonFormatter = jsonFormatter;
    }

    public JsonExporter() {
        this(new ModelAnalyzer(), new ConceptJsonMapper(), new JsonFormatter());
    }

    public String exportToJson(Model model) {
        try {
            log.debug("Starting OFN JSON export");

            ModelStructure structure = modelAnalyzer.analyzeModel(model);

            ConceptData conceptData = conceptJsonMapper.processAllConcepts(model, structure);

            String jsonResult = jsonFormatter.formatAsJson(structure, conceptData);

            log.debug("OFN JSON export completed successfully");
            return jsonResult;

        } catch (Exception e) {
            log.error("Error during OFN JSON export: {}", e.getMessage(), e);
            throw new JsonExportException("Failed to export to OFN JSON format: " + e.getMessage(), e);
        }
    }
}
