package com.dia.ismdtoolbackend.ofn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The OFN slovníky specification the converter conforms to: the JSON-LD context and the JSON Schema
 * bundled in {@value #CONTEXT_RESOURCE} and {@value #SCHEMA_RESOURCE}.
 * <p>
 * These two files are the single source of truth. A new OFN version is adopted by replacing them;
 * the context URL written to the output is read from the schema, which pins it.
 */
public final class OfnSpecification {

    public static final String CONTEXT_RESOURCE = "ofn/slovniky/kontext.jsonld";
    public static final String SCHEMA_RESOURCE = "ofn/slovniky/schema.json";

    /** Key of the concept list in a vocabulary document; the schema and context both use it. */
    public static final String CONCEPTS_KEY = "pojmy";

    private static volatile OfnSpecification bundled;

    private final OfnContextIndex contextIndex;
    private final JsonNode schemaDocument;
    private final Schema schema;
    private final Map<String, Schema> conceptSchemasByType;
    private final Set<List<String>> requiredOfEveryConcept;
    private final String contextUrl;
    private final OfnIdValueRules idValueRules;

    public OfnSpecification(JsonNode contextDocument, JsonNode schemaDocument) {
        this.contextIndex = new OfnContextIndex(contextDocument);
        this.schemaDocument = schemaDocument;

        // Czech messages: the schema's failures are shown to users next to ISMD's own (Czech) issue texts.
        SchemaRegistryConfig config = SchemaRegistryConfig.builder().formatAssertionsEnabled(true)
                .locale(Locale.forLanguageTag("cs")).build();
        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
                builder -> builder.schemaRegistryConfig(config));
        this.schema = registry.getSchema(schemaDocument);

        Map<String, Schema> variants = new LinkedHashMap<>();
        for (JsonNode variant : conceptVariants()) {
            variants.put(variant.path("title").asText(), registry.getSchema(variant));
        }
        this.conceptSchemasByType = Collections.unmodifiableMap(variants);
        this.requiredOfEveryConcept = readRequiredOfEveryConcept();
        this.contextUrl = readContextUrl(schemaDocument);
        this.idValueRules = new OfnIdValueRules(contextIndex, schemaDocument, config.getRegularExpressionFactory());
    }

    /** The specification bundled with the application (loaded once). */
    public static OfnSpecification bundled() {
        OfnSpecification result = bundled;
        if (result == null) {
            synchronized (OfnSpecification.class) {
                result = bundled;
                if (result == null) {
                    ObjectMapper mapper = new ObjectMapper();
                    result = new OfnSpecification(readResource(mapper, CONTEXT_RESOURCE),
                            readResource(mapper, SCHEMA_RESOURCE));
                    bundled = result;
                }
            }
        }
        return result;
    }

    public OfnContextIndex contextIndex() {
        return contextIndex;
    }

    public JsonNode schemaDocument() {
        return schemaDocument;
    }

    /** What the schema allows as a text value of each {@code @id} field, checked as the schema checks it. */
    public OfnIdValueRules idValueRules() {
        return idValueRules;
    }

    /** The whole-document schema. */
    public Schema schema() {
        return schema;
    }

    /**
     * Concept variants of the schema ({@code pojmy.items.anyOf}) by their title, e.g. "Třída".
     * The schema's {@code anyOf} is open (every concept passes as "Pojem"); its intent is that a
     * concept of each type satisfies that type's variant.
     */
    public Map<String, Schema> conceptSchemasByType() {
        return conceptSchemasByType;
    }

    /**
     * The fields every concept variant requires, as paths in a concept: its own ({@code [název]}) and those of its
     * objects ({@code [název, cs]}). What only some variants require (e.g. {@code obor-hodnot}) is not among them.
     */
    public Set<List<String>> requiredOfEveryConcept() {
        return requiredOfEveryConcept;
    }

    /** The {@code @context} value the schema requires in a document. */
    public String contextUrl() {
        return contextUrl;
    }

    private Iterable<JsonNode> conceptVariants() {
        return schemaDocument.path("properties").path(CONCEPTS_KEY).path("items").path("anyOf");
    }

    private Set<List<String>> readRequiredOfEveryConcept() {
        Set<List<String>> common = null;
        for (JsonNode variant : conceptVariants()) {
            Set<List<String>> required = new LinkedHashSet<>();
            variant.path("required").forEach(field -> required.add(List.of(field.asText())));
            variant.path("properties").properties().forEach(property -> property.getValue().path("required")
                    .forEach(field -> required.add(List.of(property.getKey(), field.asText()))));
            if (common == null) {
                common = required;
            } else {
                common.retainAll(required);
            }
        }
        return common == null ? Set.of() : Set.copyOf(common);
    }

    /** The schema pins {@code @context} as a const (or as a const an array must contain). */
    private static String readContextUrl(JsonNode schemaDocument) {
        JsonNode contextSchema = schemaDocument.path("properties").path("@context");
        for (JsonNode option : contextSchema.path("oneOf")) {
            if (option.has("const")) {
                return option.get("const").asText();
            }
        }
        if (contextSchema.has("const")) {
            return contextSchema.get("const").asText();
        }
        throw new IllegalStateException("OFN schema does not pin the @context URL");
    }

    private static JsonNode readResource(ObjectMapper mapper, String path) {
        try (InputStream in = OfnSpecification.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing bundled OFN resource: " + path);
            }
            return mapper.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read bundled OFN resource: " + path, e);
        }
    }
}
