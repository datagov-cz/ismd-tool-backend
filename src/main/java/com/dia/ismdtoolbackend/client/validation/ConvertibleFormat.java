package com.dia.ismdtoolbackend.client.validation;

import org.springframework.http.MediaType;

import java.util.Arrays;
import java.util.Optional;

/**
 * Upload formats the validator converts to OFN. The validator tells XLSX by the file name and Archi from EA by
 * the XML header, which it reads only from a part whose content type names XML; {@link #partType} sets that.
 */
public enum ConvertibleFormat {

    XLSX("xlsx", MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")),
    XML("xml", MediaType.APPLICATION_XML),
    XMI("xmi", MediaType.APPLICATION_XML);

    private final String extension;
    private final MediaType partType;

    ConvertibleFormat(String extension, MediaType partType) {
        this.extension = extension;
        this.partType = partType;
    }

    public static Optional<ConvertibleFormat> fromExtension(String extension) {
        return Arrays.stream(values()).filter(f -> f.extension.equalsIgnoreCase(extension)).findFirst();
    }

    String partFileName() {
        return "vocabulary." + extension;
    }

    MediaType partType() {
        return partType;
    }
}
