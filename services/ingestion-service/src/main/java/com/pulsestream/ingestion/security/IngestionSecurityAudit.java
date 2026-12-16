package com.pulsestream.ingestion.security;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.trace.Span;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class IngestionSecurityAudit {

    private static final Logger log = LoggerFactory.getLogger(IngestionSecurityAudit.class);
    private static final long LOG_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final MeterRegistry registry;
    private final LongSupplier nanoTime;
    private final ConcurrentHashMap<IngestionRejection.Reason, Long> lastLogTimes = new ConcurrentHashMap<>();

    IngestionSecurityAudit(MeterRegistry registry) {
        this(registry, System::nanoTime);
    }

    IngestionSecurityAudit(MeterRegistry registry, LongSupplier nanoTime) {
        this.registry = registry;
        this.nanoTime = nanoTime;
    }

    IngestionRejection rejection(IngestionRejection.Reason reason) {
        IngestionRejection rejection = new IngestionRejection(reason);
        record(rejection);
        return rejection;
    }

    void record(IngestionRejection rejection) {
        var reason = rejection.reason();
        String reasonTag = reason.name().toLowerCase(Locale.ROOT);
        registry.counter("pulsestream.ingestion.rejections", "reason", reasonTag).increment();

        long now = nanoTime.getAsLong();
        Long last = lastLogTimes.putIfAbsent(reason, now);
        if (last != null && (now - last < LOG_INTERVAL_NANOS || !lastLogTimes.replace(reason, last, now))) {
            return;
        }

        var span = Span.current().getSpanContext();
        log.info("event=ingestion_rejected reason={} status={} trace_id={}",
                reasonTag, rejection.status().value(), span.isValid() ? span.getTraceId() : "-");
    }
}
