package com.dia.ismdtoolbackend.utility;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

/**
 * Stored timestamps carry no zone; they are written in the JVM's zone. Anything sent to a client must say
 * which instant it means.
 */
public final class StoredTimestamps {

    /** Always six fraction digits, so the strings sort in time order. */
    private static final DateTimeFormatter FIXED_WIDTH = new DateTimeFormatterBuilder().appendInstant(6).toFormatter();

    private StoredTimestamps() {
    }

    /** The instant a stored timestamp means, at full precision; null stays null. */
    public static Instant toInstant(LocalDateTime stored) {
        return stored == null ? null : stored.atZone(ZoneId.systemDefault()).toInstant();
    }

    /** {@link #toInstant} as a fixed-width ISO 8601 UTC string; null stays null. */
    public static String format(LocalDateTime stored) {
        Instant instant = toInstant(stored);
        return instant == null ? null : FIXED_WIDTH.format(instant);
    }
}
