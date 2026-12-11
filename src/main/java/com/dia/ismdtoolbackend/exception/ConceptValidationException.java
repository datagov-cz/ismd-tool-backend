package com.dia.ismdtoolbackend.exception;

public class ConceptValidationException extends RuntimeException {

    /** The problems without the intro; null when the message is one sentence. */
    private final String problems;

    public ConceptValidationException(String message) {
        super(message);
        this.problems = null;
    }

    /** "{@code intro}: {@code problems}", the problems kept apart so a caller can name the source itself. */
    public ConceptValidationException(String intro, String problems) {
        super(intro + ": " + problems);
        this.problems = problems;
    }

    /** The problems without the intro, or the whole message when there is no intro. */
    public String problems() {
        return problems == null ? getMessage() : problems;
    }
}
