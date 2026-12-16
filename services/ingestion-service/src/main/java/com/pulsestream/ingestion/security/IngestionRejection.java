package com.pulsestream.ingestion.security;

import org.springframework.http.HttpStatus;

public final class IngestionRejection extends RuntimeException {

    enum Reason {
        INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED),
        UNAUTHORIZED_PRODUCER(HttpStatus.FORBIDDEN),
        MALFORMED_REQUEST(HttpStatus.BAD_REQUEST),
        BODY_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE),
        UNSUPPORTED_ENCODING(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
        UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
        RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),
        LIMITER_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE);

        private final HttpStatus status;

        Reason(HttpStatus status) {
            this.status = status;
        }
    }

    private final Reason reason;
    private final long retryAfterSeconds;

    IngestionRejection(Reason reason) {
        this(reason, 0);
    }

    IngestionRejection(Reason reason, long retryAfterSeconds) {
        super(reason.name(), null, false, false);
        this.reason = reason;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    Reason reason() {
        return reason;
    }

    public HttpStatus status() {
        return reason.status;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
