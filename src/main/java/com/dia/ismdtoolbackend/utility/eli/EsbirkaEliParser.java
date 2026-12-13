package com.dia.ismdtoolbackend.utility.eli;

import com.dia.ismdtoolbackend.utility.security.SparqlIriValidator;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

public final class EsbirkaEliParser {

    private static final String CANONICAL_DOMAIN = "https://opendata.eselpoint.gov.cz/esel-esb";
    private static final String ELI_CZ = "/eli/cz/";
    private static final String RELATIVE_ELI_CZ = "eli/cz/";

    private static final String ELI_MARKER = "/eli/";
    private static final String DOKUMENT_SEGMENT = "dokument";

    private EsbirkaEliParser() {
    }

    public static ParsedEli parse(String url) {
        if (url == null || url.isBlank()) {
            return invalid(url);
        }
        String normalized = normalizeHost(url);
        if (!SparqlIriValidator.isEsbirkaEliIri(normalized)) {
            return invalid(url);
        }
        int eliIdx = normalized.indexOf(ELI_MARKER);
        if (eliIdx < 0) {
            return invalid(url);
        }
        String eliPath = normalized.substring(eliIdx);
        String pathBody = eliPath.substring(ELI_MARKER.length());
        String[] segs = pathBody.split("/");
        if (segs.length < 4 || !"cz".equals(segs[0])) {
            return invalid(url);
        }
        String sbirkaCode = segs[1];
        Integer lawYear = parseIntOrNull(segs[2]);
        String lawNumber = segs[3];
        if (lawYear == null || lawNumber.isBlank()) {
            return invalid(url);
        }

        String lawEliPath = ELI_MARKER + "cz/" + sbirkaCode + "/" + lawYear + "/" + lawNumber;
        String lawIri = CANONICAL_DOMAIN + lawEliPath;

        if (segs.length == 4) {
            return new ParsedEli(url, CANONICAL_DOMAIN, lawEliPath,
                    lawIri, null, null, lawNumber, lawYear, sbirkaCode,
                    null, List.of(), ParsedEli.Level.LAW, null);
        }

        String dateSeg = segs[4];
        LocalDate versionDate = parseDateOrNull(dateSeg);
        String versionEliPath = lawEliPath + "/" + dateSeg;
        String versionIri = CANONICAL_DOMAIN + versionEliPath;

        if (segs.length == 5) {
            return new ParsedEli(url, CANONICAL_DOMAIN, versionEliPath,
                    lawIri, versionIri, null, lawNumber, lawYear, sbirkaCode,
                    versionDate, List.of(), ParsedEli.Level.VERSION, null);
        }

        if (!DOKUMENT_SEGMENT.equals(segs[5])) {
            return invalid(url);
        }

        // segs[5] is the document root, the single parentless node of a version's fragment tree —
        // itself a real, typed node, so `<versionIri>/dokument` resolves with no container below it.
        // segs[6], when present, is the structural container (norma, poznamkypodcarou, postfix, …),
        // which may likewise stand alone: a container root is a citable target in its own right.
        String container = segs.length > 6 && !segs[6].isBlank() ? stripSiblingSuffix(segs[6]) : null;
        List<ParsedEli.FragmentSegment> fragmentSegments = new ArrayList<>();
        for (int i = 7; i < segs.length; i++) {
            fragmentSegments.add(splitSegment(segs[i]));
        }
        String fragmentIri = CANONICAL_DOMAIN + eliPath;
        return new ParsedEli(url, CANONICAL_DOMAIN, eliPath,
                lawIri, versionIri, fragmentIri, lawNumber, lawYear, sbirkaCode,
                versionDate, List.copyOf(fragmentSegments), ParsedEli.Level.FRAGMENT,
                container);
    }

    /**
     * The canonical e-Sbírka IRI of an ELI reference, whatever its host: everything before the first
     * {@code /eli/cz/} is replaced by {@code https://opendata.eselpoint.gov.cz/esel-esb}, and a relative
     * {@code /eli/cz/…} or {@code eli/cz/…} gets that domain. The same rule as the validator's spreadsheet
     * conversion. A value without {@code eli/cz/} is returned as supplied.
     */
    public static String canonicalizeHost(String url) {
        return normalizeHost(url);
    }

    static String normalizeHost(String url) {
        if (url.startsWith(RELATIVE_ELI_CZ)) {
            return CANONICAL_DOMAIN + "/" + url;
        }
        int eli = url.indexOf(ELI_CZ);
        return eli < 0 ? url : CANONICAL_DOMAIN + url.substring(eli);
    }

    private static ParsedEli invalid(String url) {
        return new ParsedEli(url, null, null, null, null, null, null, null, null, null, List.of(), null, null);
    }

    private static Integer parseIntOrNull(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate parseDateOrNull(String s) {
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Drops the {@code :N} sibling suffix real container IRIs carry ({@code postfix:2} → {@code postfix}). */
    private static String stripSiblingSuffix(String seg) {
        int colon = seg.indexOf(':');
        return colon < 0 ? seg : seg.substring(0, colon);
    }

    private static ParsedEli.FragmentSegment splitSegment(String seg) {
        int us = seg.indexOf('_');
        if (us <= 0 || us >= seg.length() - 1) {
            return new ParsedEli.FragmentSegment(seg, "");
        }
        return new ParsedEli.FragmentSegment(seg.substring(0, us), seg.substring(us + 1));
    }
}
