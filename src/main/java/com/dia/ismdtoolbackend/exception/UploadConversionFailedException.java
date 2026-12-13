package com.dia.ismdtoolbackend.exception;

import lombok.Getter;

/** The validator answered that it cannot convert the uploaded file; {@code validatorErrorCode} is its own code. */
@Getter
public class UploadConversionFailedException extends RuntimeException {

    private final String validatorErrorCode;

    public UploadConversionFailedException(String message, String validatorErrorCode) {
        super(message);
        this.validatorErrorCode = validatorErrorCode;
    }
}
