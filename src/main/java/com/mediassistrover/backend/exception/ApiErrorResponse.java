package com.mediassistrover.backend.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;

@Schema(description = "Định dạng lỗi thống nhất của API")
public record ApiErrorResponse(
        Instant timestamp,
        int status,
        String error,
        String message,
        String path,
        String correlationId,
        List<FieldViolation> violations,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long retryAfterMs
) {
    public ApiErrorResponse(Instant timestamp, int status, String error, String message,
                            String path, String correlationId, List<FieldViolation> violations) {
        this(timestamp, status, error, message, path, correlationId, violations, null);
    }

    public record FieldViolation(String field, String message) {
    }
}
