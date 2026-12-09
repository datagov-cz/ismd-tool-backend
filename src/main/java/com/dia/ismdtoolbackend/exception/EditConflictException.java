package com.dia.ismdtoolbackend.exception;

import java.util.Optional;
import java.util.function.Supplier;

/** An edit was made against a revision that is no longer the stored one: someone saved in between. */
public class EditConflictException extends RuntimeException {

    public EditConflictException(String message) {
        super(message);
    }

    /**
     * Refuses the edit when the caller sent the revision it loaded and the stored one differs. A caller that
     * sends none (diagram commit, working-copy sync) is not checked.
     */
    public static void requireRevision(Long expected, Supplier<Optional<Long>> stored, String message) {
        if (expected == null) {
            return;
        }
        Long current = stored.get().orElse(null);
        if (!expected.equals(current)) {
            throw new EditConflictException(message);
        }
    }
}
