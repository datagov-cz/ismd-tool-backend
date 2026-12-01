package com.dia.ismdtoolbackend.utility;

import com.dia.ismdtoolbackend.controller.dto.OntologySummaryDto;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.mapper.OntologyMetadataMapperImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

class StoredTimestampsTest {

    private static final Instant CHANGE = Instant.parse("2026-11-19T08:59:15.274979Z");

    private final TimeZone original = TimeZone.getDefault();

    @AfterEach
    void restoreZone() {
        TimeZone.setDefault(original);
    }

    /** The same change stored by servers in different zones reads as the same instant. */
    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Europe/Prague", "America/New_York"})
    void theInstantDoesNotDependOnTheServerZone(String zone) {
        TimeZone.setDefault(TimeZone.getTimeZone(zone));
        LocalDateTime stored = LocalDateTime.ofInstant(CHANGE, ZoneId.systemDefault());

        assertThat(StoredTimestamps.toInstant(stored)).isEqualTo(CHANGE);
        assertThat(StoredTimestamps.format(stored)).isEqualTo("2026-11-19T08:59:15.274979Z");
    }

    @ParameterizedTest
    @CsvSource({"UTC, 2026-07-01T12:00:00Z", "Europe/Prague, 2026-07-01T10:00:00Z"})
    void theResponseCarriesTheOffset(String zone, String expected) {
        TimeZone.setDefault(TimeZone.getTimeZone(zone));
        OntologyMetadataEntity entity = new OntologyMetadataEntity();
        entity.setUpdatedAt(LocalDateTime.of(2026, 7, 1, 12, 0));

        OntologySummaryDto summary = new OntologyMetadataMapperImpl().toSummary(entity);

        assertThat(JsonMapper.builder().build().writeValueAsString(summary))
                .contains("\"updatedAt\":\"" + expected + "\"");
    }

    @Test
    void formattedTimesSortInTimeOrder() {
        LocalDateTime base = LocalDateTime.of(2026, 1, 1, 10, 0);

        assertThat(List.of(StoredTimestamps.format(base), StoredTimestamps.format(base.plusNanos(1_000)),
                StoredTimestamps.format(base.plusNanos(270_000_000)), StoredTimestamps.format(base.plusSeconds(1))))
                .isSorted();
    }

    @Test
    void nullStaysNull() {
        assertThat(StoredTimestamps.toInstant(null)).isNull();
        assertThat(StoredTimestamps.format(null)).isNull();
    }
}
