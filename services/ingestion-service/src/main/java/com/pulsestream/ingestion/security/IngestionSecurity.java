package com.pulsestream.ingestion.security;

import com.pulsestream.ingestion.dto.TelemetryIngestionRequestDto;
import org.springframework.dao.DataAccessException;

import static com.pulsestream.ingestion.security.IngestionRejection.Reason.*;

public final class IngestionSecurity {

    private final ProducerRateLimiter limiter;
    private final IngestionSecurityAudit audit;

    IngestionSecurity(ProducerRateLimiter limiter, IngestionSecurityAudit audit) {
        this.limiter = limiter;
        this.audit = audit;
    }

    public void authorize(ProducerIdentity identity, TelemetryIngestionRequestDto event) {
        if (identity == null) {
            throw audit.rejection(INVALID_CREDENTIALS);
        }
        if (!identity.tenantId().equals(event.tenantId()) || !identity.source().equals(event.source())) {
            throw audit.rejection(UNAUTHORIZED_PRODUCER, identity);
        }
    }

    void checkQuota(ProducerIdentity identity) {
        long retryAfterMillis;
        try {
            retryAfterMillis = limiter.retryAfterMillis(identity);
        } catch (DataAccessException ex) {
            throw audit.rejection(LIMITER_UNAVAILABLE, identity);
        }

        if (retryAfterMillis > 0) {
            IngestionRejection rejection = new IngestionRejection(RATE_LIMITED, Math.ceilDiv(retryAfterMillis, 1000));
            audit.record(rejection, identity);
            throw rejection;
        }
    }
}
