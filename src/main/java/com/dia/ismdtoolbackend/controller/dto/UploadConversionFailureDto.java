package com.dia.ismdtoolbackend.controller.dto;

/**
 * Why the validator could not convert an uploaded file.
 *
 * @param validatorErrorCode the validator's own error code, e.g. {@code EXCEL_READ_FAILED}; null when it sent none
 */
public record UploadConversionFailureDto(String validatorErrorCode) {
}
