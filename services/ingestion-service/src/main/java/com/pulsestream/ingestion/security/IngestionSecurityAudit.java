package com.pulsestream.ingestion.security;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.trace.Span;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class IngestionSecurityAudit {

    private static final Logger log = LoggerFactory.getLogger(IngestionSecurityAudit.class);
    private final MeterRegistry registry;

    IngestionSecurityAudit(MeterRegistry registry) {
        this.registry = registry;
    }

    IngestionRejection rejection(IngestionRejection.Reason reason) {
        IngestionRejection rejection = new IngestionRejection(reason);
        record(rejection);
        return rejection;
    }

    void record(IngestionRejection rejection) {
        String reason = rejection.getMessage().toLowerCase(Locale.ROOT);
        int status = rejection.status().value();
        var span = Span.current().getSpanContext();
        registry.counter("pulsestream.ingestion.rejections", "reason", reason).increment();
        log.info("event=ingestion_rejected reason={} status={} trace_id={}",
                reason, status, span.isValid() ? span.getTraceId() : "-");
    }
}
