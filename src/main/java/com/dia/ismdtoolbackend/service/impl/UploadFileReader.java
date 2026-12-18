package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.client.validation.ConvertibleFormat;
import com.dia.ismdtoolbackend.client.validation.ValidationConversionClient;
import com.dia.ismdtoolbackend.exception.ConversionException;
import com.dia.ismdtoolbackend.ofn.OfnJsonLdParser;
import com.dia.ismdtoolbackend.exception.EmptyFileException;
import com.dia.ismdtoolbackend.exception.OntologyUploadException;
import com.dia.ismdtoolbackend.exception.OntologyUploadFileTooLargeException;
import com.dia.ismdtoolbackend.exception.OntologyUploadParseException;
import com.dia.ismdtoolbackend.exception.OntologyUploadParseTimeoutException;
import com.dia.ismdtoolbackend.exception.UnsupportedRdfFormatException;
import com.dia.ismdtoolbackend.exception.ValidationServiceUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.riot.system.StreamRDFLib;
import org.apache.jena.riot.system.StreamRDFWrapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Reads an uploaded file into a model, within the size and parse-time limits. Turtle and JSON-LD are parsed as
 * they are; XLSX, Archi XML and EA XMI are first converted to Turtle by the validator.
 */
@Component
@Slf4j
class UploadFileReader {

    private final String maxFileSizeConfig;
    private final int rdfParsingTimeoutSeconds;
    private final ValidationConversionClient conversionClient;

    /** Bounded: a full pool rejects the upload (503) instead of starting more parsers. */
    private final ExecutorService parseExecutor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(8), runnable -> {
                Thread t = new Thread(runnable, "upload-parse");
                t.setDaemon(true);
                return t;
            });

    UploadFileReader(@Value("${spring.servlet.multipart.max-file-size:10MB}") String maxFileSizeConfig,
                     @Value("${rdf.parsing.timeout:60}") int rdfParsingTimeoutSeconds,
                     ValidationConversionClient conversionClient) {
        this.maxFileSizeConfig = maxFileSizeConfig;
        this.rdfParsingTimeoutSeconds = rdfParsingTimeoutSeconds;
        this.conversionClient = conversionClient;
    }

    /** The format the validator converts, decided by the file's extension only. */
    static Optional<ConvertibleFormat> convertibleFormat(MultipartFile file) {
        String fileName = file.getOriginalFilename();
        if (fileName == null || fileName.lastIndexOf('.') < 0) {
            return Optional.empty();
        }
        return ConvertibleFormat.fromExtension(fileName.substring(fileName.lastIndexOf('.') + 1));
    }

    Lang determineRDFFormat(MultipartFile file) {
        String fileName = file.getOriginalFilename();
        if (fileName != null) {
            String extension = fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase();

            switch (extension) {
                case "ttl", "turtle":
                    return Lang.TURTLE;
                case "jsonld", "json-ld":
                    return Lang.JSONLD;
                default:
                    break;
            }
        }

        String contentType = file.getContentType();
        if (contentType != null) {
            if (contentType.contains("turtle")) {
                return Lang.TURTLE;
            } else if (contentType.contains("json")) {
                return Lang.JSONLD;
            }
        }
        return null;
    }

    /** Rejects an empty, oversized or unsupported file, then parses it. */
    Model read(MultipartFile file) throws IOException {
        if (file.isEmpty()) {
            throw new EmptyFileException("Nahraný soubor je prázdný.");
        }

        long maxBytes = DataSize.parse(maxFileSizeConfig).toBytes();
        if (file.getSize() > maxBytes) {
            throw new OntologyUploadFileTooLargeException(
                    String.format("Soubor překračuje maximální povolenou velikost (%d MB).", maxBytes / (1024 * 1024))
            );
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(rdfParsingTimeoutSeconds);
        Optional<ConvertibleFormat> convertible = convertibleFormat(file);
        if (convertible.isPresent()) {
            byte[] turtle = conversionClient.convertToTurtle(file.getBytes(), convertible.get())
                    .getBytes(StandardCharsets.UTF_8);
            try {
                return getOntologyModel(() -> new ByteArrayInputStream(turtle), Lang.TURTLE, deadlineNanos);
            } catch (OntologyUploadParseException e) {
                throw new ValidationServiceUnavailableException("Validační služba",
                        "Validator converted an uploaded " + convertible.get() + " file to unreadable Turtle", e);
            }
        }

        Lang rdfLang = determineRDFFormat(file);
        if (rdfLang == null) {
            throw new UnsupportedRdfFormatException(
                    "Nepodporovaný formát souboru. Nahrajte Turtle (.ttl), JSON-LD (.jsonld), Excel (.xlsx), "
                            + "Archi (.xml) nebo Enterprise Architect (.xml, .xmi).");
        }

        return getOntologyModel(file::getInputStream, rdfLang, deadlineNanos);
    }

    /** Opens the bytes to parse. */
    @FunctionalInterface
    private interface Source {
        InputStream open() throws IOException;
    }

    /**
     * Parses on a worker from a small shared pool, streaming the file. The request answers when the
     * deadline passes, and the parse stops then too: the input stream and the triple sink both throw past
     * the deadline, so no parser keeps running, and its half-built model is dropped. The deadline is set when
     * reading starts, so a conversion and the parse of its output share it.
     */
    private Model getOntologyModel(Source source, Lang rdfLang, long deadlineNanos) throws IOException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            throw parseTimeout();
        }
        Future<Model> future = parseExecutor.submit(() -> parse(source, rdfLang, deadlineNanos));
        try {
            return future.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw parseTimeout();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (ParseDeadline.isCause(cause)) {
                throw parseTimeout();
            }
            throw new OntologyUploadParseException("Chyba při zpracování RDF souboru: " + cause.getMessage(), cause);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new OntologyUploadException("Zpracování RDF souboru bylo přerušeno.");
        }
    }

    private static Model parse(Source source, Lang rdfLang, long deadlineNanos) throws IOException {
        Model model = ModelFactory.createDefaultModel();
        StreamRDF sink = new StreamRDFWrapper(StreamRDFLib.graph(model.getGraph())) {
            @Override
            public void triple(Triple triple) {
                ParseDeadline.check(deadlineNanos);
                super.triple(triple);
            }
        };
        try (InputStream in = new ParseDeadline.Stream(source.open(), deadlineNanos)) {
            if (rdfLang == Lang.JSONLD) {
                OfnJsonLdParser.parse(in, sink);
            } else {
                RDFParser.source(in).lang(rdfLang).parse(sink);
            }
        }
        return model;
    }

    private OntologyUploadParseTimeoutException parseTimeout() {
        log.error("RDF parsing timed out after {} seconds", rdfParsingTimeoutSeconds);
        return new OntologyUploadParseTimeoutException(
                "Zpracování RDF souboru překročilo časový limit (" + rdfParsingTimeoutSeconds + " s).");
    }

    /** The parse deadline, enforced on the bytes read and on the triples emitted. */
    static final class ParseDeadline extends RuntimeException {

        private ParseDeadline() {
            super("RDF parse deadline passed", null, false, false);
        }

        static void check(long deadlineNanos) {
            if (System.nanoTime() - deadlineNanos > 0 || Thread.currentThread().isInterrupted()) {
                throw new ParseDeadline();
            }
        }

        static boolean isCause(Throwable t) {
            for (Throwable c = t; c != null; c = c.getCause()) {
                if (c instanceof ParseDeadline) {
                    return true;
                }
            }
            return false;
        }

        static final class Stream extends FilterInputStream {
            private final long deadlineNanos;

            Stream(InputStream in, long deadlineNanos) {
                super(in);
                this.deadlineNanos = deadlineNanos;
            }

            @Override
            public int read() throws IOException {
                check(deadlineNanos);
                return super.read();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                check(deadlineNanos);
                return super.read(b, off, len);
            }
        }
    }

    String convertModelToTtl(Model model) throws RuntimeException {
        try {
            StringWriter writer = new StringWriter();
            model.write(writer, "TTL");
            return writer.toString();
        } catch (Exception e) {
            log.error("Failed to convert Model to TTL", e);
            throw new ConversionException("Failed to convert Model to TTL: " + e.getMessage(), e);
        }
    }
}
