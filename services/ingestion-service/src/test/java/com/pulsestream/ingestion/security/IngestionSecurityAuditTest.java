package com.pulsestream.ingestion.security;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static com.pulsestream.ingestion.security.IngestionRejection.Reason.INVALID_CREDENTIALS;
import static com.pulsestream.ingestion.security.IngestionRejection.Reason.UNAUTHORIZED_PRODUCER;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class IngestionSecurityAuditTest {

    @Test
    void namesTheProducerAndThrottlesEachOneSeparately(CapturedOutput output) {
        var audit = new IngestionSecurityAudit(new SimpleMeterRegistry(), () -> 0L);
        var noisy = new ProducerIdentity("factory-01", "gateway");
        var other = new ProducerIdentity("factory-02", "gateway");

        IntStream.range(0, 100).forEach(i -> audit.rejection(UNAUTHORIZED_PRODUCER, noisy));
        audit.rejection(UNAUTHORIZED_PRODUCER, other);
        audit.rejection(INVALID_CREDENTIALS);

        assertThat(output.getAll().lines().filter(line -> line.contains(
                "reason=unauthorized_producer status=403 tenant=factory-01 source=gateway"))).hasSize(1);
        assertThat(output.getAll().lines().filter(line -> line.contains(
                "reason=unauthorized_producer status=403 tenant=factory-02 source=gateway"))).hasSize(1);
        assertThat(output.getAll()).contains("reason=invalid_credentials status=401 tenant=- source=-");
    }

    @Test
    void boundsConcurrentLogsByReasonAndCountsEveryRejection(CapturedOutput output) {
        var meters = new SimpleMeterRegistry();
        var now = new AtomicLong();
        var audit = new IngestionSecurityAudit(meters, now::get);

        IntStream.range(0, 500).parallel().forEach(i -> audit.rejection(INVALID_CREDENTIALS));
        audit.rejection(UNAUTHORIZED_PRODUCER);

        now.set(TimeUnit.MINUTES.toNanos(1) - 1);
        audit.rejection(INVALID_CREDENTIALS);
        assertThat(output.getAll().lines().filter(line -> line.contains("reason=invalid_credentials status=401")))
                    .hasSize(1);
        assertThat(output.getAll()).contains("reason=unauthorized_producer status=403");

        now.incrementAndGet();
        IntStream.range(0, 500).parallel().forEach(i -> audit.rejection(INVALID_CREDENTIALS));
        assertThat(output.getAll().lines().filter(line -> line.contains("reason=invalid_credentials status=401")))
                    .hasSize(2);
        assertThat(meters.get("pulsestream.ingestion.rejections").tag("reason", "invalid_credentials")
                    .counter().count()).isEqualTo(1001);
        assertThat(meters.get("pulsestream.ingestion.rejections").tag("reason", "unauthorized_producer")
                    .counter().count()).isEqualTo(1);
    }
}
