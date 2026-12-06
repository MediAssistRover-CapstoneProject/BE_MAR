package com.mediassistrover.backend.exception;

public final class MappingControlRateLimitException extends RuntimeException {
    private final long retryAfterMs;

    public MappingControlRateLimitException(long minIntervalMs, long retryAfterMs) {
        super("Wait at least " + minIntervalMs + " ms between movement commands");
        this.retryAfterMs = retryAfterMs;
    }

    public long retryAfterMs() {
        return retryAfterMs;
    }
}
