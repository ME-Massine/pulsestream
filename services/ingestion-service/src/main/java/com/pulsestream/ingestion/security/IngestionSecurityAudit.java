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
    private final ConcurrentHashMap<LogKey, Long> lastLogTimes = new ConcurrentHashMap<>();

    IngestionSecurityAudit(MeterRegistry registry) {
        this(registry, System::nanoTime);
    }

    IngestionSecurityAudit(MeterRegistry registry, LongSupplier nanoTime) {
        this.registry = registry;
        this.nanoTime = nanoTime;
    }

    /** Records a rejection for a caller that did not present a valid credential. */
    IngestionRejection rejection(IngestionRejection.Reason reason) {
        return rejection(reason, null);
    }

    IngestionRejection rejection(IngestionRejection.Reason reason, ProducerIdentity identity) {
        IngestionRejection rejection = new IngestionRejection(reason);
        record(rejection, identity);
        return rejection;
    }

    /**
     * Counts every rejection and logs at most one per reason and producer each minute. The identity comes
     * from the credential registry, never from the request, which also bounds the number of log keys.
     */
    void record(IngestionRejection rejection, ProducerIdentity identity) {
        var reason = rejection.reason();
        String reasonTag = reason.name().toLowerCase(Locale.ROOT);
        registry.counter("pulsestream.ingestion.rejections", "reason", reasonTag).increment();

        long now = nanoTime.getAsLong();
        var key = new LogKey(reason, identity);
        Long last = lastLogTimes.putIfAbsent(key, now);
        if (last != null && (now - last < LOG_INTERVAL_NANOS || !lastLogTimes.replace(key, last, now))) {
            return;
        }

        var span = Span.current().getSpanContext();
        log.info("event=ingestion_rejected reason={} status={} tenant={} source={} trace_id={}",
                reasonTag, rejection.status().value(),
                identity == null ? "-" : identity.tenantId(), identity == null ? "-" : identity.source(),
                span.isValid() ? span.getTraceId() : "-");
    }

    private record LogKey(IngestionRejection.Reason reason, ProducerIdentity identity) {}
}
