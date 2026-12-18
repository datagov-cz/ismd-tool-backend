package com.dia.ismdtoolbackend.utility;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

/** Tells a duplicate value from the other reasons a row is refused (too long, missing, dangling reference). */
public final class UniqueViolation {

    private UniqueViolation() {
    }

    /** Spring translates a unique violation to either form, depending on its version. */
    public static boolean is(DataIntegrityViolationException e) {
        return e instanceof DuplicateKeyException
                || e.getCause() instanceof ConstraintViolationException violation
                && violation.getKind() == ConstraintViolationException.ConstraintKind.UNIQUE;
    }
}
