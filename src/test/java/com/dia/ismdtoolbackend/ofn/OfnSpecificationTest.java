package com.dia.ismdtoolbackend.ofn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.Error;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OfnSpecificationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private OfnSpecification specification() throws Exception {
        JsonNode context = mapper.readTree("""
                {"@context": {"iri": "@id", "typ": "@type"}}
                """);
        JsonNode schema = mapper.readTree("""
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "type": "object",
                  "properties": {
                    "@context": {"const": "https://example.org/context.jsonld"},
                    "iri": {"type": "string", "format": "iri"},
                    "pojmy": {"type": "array", "items": {"anyOf": []}}
                  }
                }
                """);
        return new OfnSpecification(context, schema);
    }

    /**
     * In draft 2020-12 "format" is only an annotation unless format assertions are switched on.
     * The OFN schema relies on "format": "iri", so a bad IRI must be reported.
     */
    @Test
    void schema_assertsFormats() throws Exception {
        OfnSpecification specification = specification();

        assertThat(specification.schema().validate(mapper.readTree("{\"iri\": \"not an iri\"}"))).isNotEmpty();
        assertThat(specification.schema().validate(mapper.readTree("{\"iri\": \"https://example.org/a\"}"))).isEmpty();
    }

    /** Schema failures are shown to users next to ISMD's own Czech issue texts. */
    @Test
    void schema_reportsInCzech() throws Exception {
        assertThat(specification().schema().validate(mapper.readTree("{\"iri\": 1}")))
                .singleElement().extracting(Error::getMessage).asString()
                .doesNotContain("found").contains("nalezeno");
    }
}
