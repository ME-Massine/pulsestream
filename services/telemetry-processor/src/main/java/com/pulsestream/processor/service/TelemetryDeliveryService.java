package com.pulsestream.processor.service;

import com.pulsestream.processor.config.TelemetryProcessorKafkaProperties;
import com.pulsestream.processor.exception.AnomalyStateException;
import com.pulsestream.processor.model.DeadLetterEvent;
import com.pulsestream.processor.model.TelemetryEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Locale;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** The listener may return only after a complete durable outcome commits. */
@Service
public class TelemetryDeliveryService {
    private final ClassificationCoordinator classifications;
    private final TransactionTemplate transaction;
    private final DeliveryOutbox outbox;
    private final TelemetryNormalizationService normalizer;
    private final AnomalyStateService state;
    private final TelemetryProcessorKafkaProperties kafka;
    private final ObjectMapper mapper;
    private final Counter consumed;
    private final Counter normal;
    private final Counter anomalous;
    private final Counter persisted;
    private final Counter persistenceFailed;
    private final MeterRegistry registry;
    private final EnumMap<Outcome, Timer> durations = new EnumMap<>(Outcome.class);

    private enum Outcome {
        NORMAL, ANOMALOUS, DUPLICATE, RECEIPT_DUPLICATE, DLQ, FAILED
    }

    public TelemetryDeliveryService(PlatformTransactionManager manager, DeliveryOutbox outbox,
            TelemetryNormalizationService normalizer, AnomalyStateService state,
            TelemetryProcessorKafkaProperties kafka, ObjectMapper mapper, ClassificationCoordinator classifications,
            MeterRegistry registry) {
        this.classifications = classifications;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.outbox = outbox;
        this.normalizer = normalizer;
        this.state = state;
        this.kafka = kafka;
        this.mapper = mapper;
        this.registry = registry;
        consumed = Counter.builder("pulsestream.raw.events.consumed")
                .description("Raw records delivered to the telemetry listener").register(registry);
        normal = counter("pulsestream.events.processed", "Committed telemetry classification revisions",
                "classification", "normal");
        anomalous = counter("pulsestream.events.processed", "Committed telemetry classification revisions",
                "classification", "anomalous");
        persisted = counter("pulsestream.persistence", "Raw delivery persistence transactions",
                "outcome", "success");
        persistenceFailed = counter("pulsestream.persistence", "Raw delivery persistence transactions",
                "outcome", "failure");
        for (Outcome outcome : Outcome.values()) {
            String label = outcome == Outcome.RECEIPT_DUPLICATE ? "duplicate" : outcome.name().toLowerCase(Locale.ROOT);
            durations.put(outcome, Timer.builder("pulsestream.processing.duration")
                    .description("Elapsed raw listener processing time through the database transaction")
                    .tag("outcome", label)
                    .serviceLevelObjectives(Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25),
                            Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250),
                            Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofMillis(2500),
                            Duration.ofSeconds(5))
                    .register(registry));
        }
    }

    public void consume(ConsumerRecord<String, TelemetryEvent> record) {
        Assert.notNull(record, "record is required");
        consumed.increment();
        Timer.Sample sample = Timer.start(registry);
        Outcome outcome = Outcome.FAILED;
        try {
            // A tombstone is not a telemetry event. Stop rather than silently acknowledging it.
            Assert.notNull(record.value(), "telemetry event is required");
            outcome = commit(record);
            if (outcome != Outcome.RECEIPT_DUPLICATE) persisted.increment();
            if (outcome == Outcome.NORMAL) normal.increment();
            if (outcome == Outcome.ANOMALOUS) anomalous.increment();
        } catch (DataAccessException | TransactionException ex) {
            persistenceFailed.increment();
            throw ex;
        } catch (AnomalyStateException ex) {
            // The state service wraps persistence errors before propagating them.
            if (ex.getCause() instanceof DataAccessException || ex.getCause() instanceof TransactionException) {
                persistenceFailed.increment();
            }
            throw ex;
        } finally {
            sample.stop(durations.get(outcome));
        }
    }

    private Outcome commit(ConsumerRecord<String, TelemetryEvent> record) {
        try {
            return transaction.execute(status -> process(record));
        } catch (InvalidTelemetryException ex) {
            // The failed processing transaction has already rolled back, including state.
            return transaction.execute(status -> deadLetter(record, ex.getCause()));
        }
    }

    private Counter counter(String name, String description, String key, String value) {
        return Counter.builder(name).description(description).tag(key, value).register(registry);
    }

    private Outcome process(ConsumerRecord<String, TelemetryEvent> record) {
        Long receipt = outbox.begin(record);
        if (receipt == null) return Outcome.RECEIPT_DUPLICATE;
        var event = record.value();
        // Only known input validation failures qualify for durable DLQ routing.
        // Unexpected exceptions and infrastructure failures must stop the listener.
        if (event.payload() == null) {
            throw new InvalidTelemetryException(new IllegalArgumentException("telemetry payload must not be null"));
        }
        var result = state.detect(normalizer.normalize(event), record);
        boolean replayed = ReplayHeaders.isReplay(record.headers());
        return switch (classifications.apply(receipt, event, result, replayed)) {
            case NORMAL -> Outcome.NORMAL;
            case ANOMALOUS -> Outcome.ANOMALOUS;
            case DUPLICATE -> Outcome.DUPLICATE;
        };
    }

    private Outcome deadLetter(ConsumerRecord<String, TelemetryEvent> record, Throwable cause) {
        Long receipt = outbox.begin(record);
        if (receipt == null) return Outcome.RECEIPT_DUPLICATE;
        var event = record.value();
        var envelope = new DeadLetterEvent(event, cause.getClass().getSimpleName() + ": " + cause.getMessage(),
                "telemetry-processor", Instant.now());
        String json;
        try {
            json = mapper.writeValueAsString(envelope);
        } catch (RuntimeException ex) {
            json = JsonMapper.builder().build().writeValueAsString(envelope);
        }
        String key = event.eventId() == null ? event.tenantId() : event.eventId().trim();
        outbox.enqueue(receipt, kafka.getTopics().getDlq(), key, json);
        return Outcome.DLQ;
    }

    private static final class InvalidTelemetryException extends RuntimeException {
        InvalidTelemetryException(Throwable cause) { super(cause); }
    }
}
