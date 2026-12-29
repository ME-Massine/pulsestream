package com.pulsestream.ingestion.config;

import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import com.pulsestream.ingestion.model.TelemetryEvent;
import com.pulsestream.ingestion.model.TelemetryPayload;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.ProducerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class KafkaProducerConfigurationTest {

    private final KafkaProducerConfiguration configuration = new KafkaProducerConfiguration();

    @Test
    void defaultPropertiesAllowBothKafkaProducersToStart() {
        var properties = new PulsestreamKafkaProperties();
        var raw = (DefaultKafkaProducerFactory<?, ?>) configuration.telemetryProducerFactory(
                properties, JsonMapper.builder().build());
        var dlq = (DefaultKafkaProducerFactory<?, ?>) configuration.dlqProducerFactory(properties);
        try (var rawProducer = raw.createProducer(); var dlqProducer = dlq.createProducer()) {
            assertThat(rawProducer).isNotNull();
            assertThat(dlqProducer).isNotNull();
        } finally {
            raw.destroy();
            dlq.destroy();
        }
    }

    @Test
    void metadataBlockingFollowsThePublishTimeoutOnBothProducers() {
        var properties = new PulsestreamKafkaProperties();
        properties.getProducer().setPublishTimeout(Duration.ofSeconds(3));
        properties.getProducer().getProperties().put("max.block.ms", "60000");

        assertThat(configuration.telemetryProducerFactory(properties, JsonMapper.builder().build())
                .getConfigurationProperties()).containsEntry("max.block.ms", 3000L);
        assertThat(configuration.dlqProducerFactory(properties).getConfigurationProperties())
                .containsEntry("max.block.ms", 3000L);

        properties.getProducer().setPublishTimeout(Duration.ZERO);
        assertThatIllegalArgumentException().isThrownBy(() -> configuration.dlqProducerFactory(properties));
    }

    @Test
    @DisplayName("should serialize telemetry event timestamps as ISO-8601 using the configured JSON mapper")
    void shouldSerializeTelemetryEventTimestampsAsIso8601UsingConfiguredJsonMapper() {
        PulsestreamKafkaProperties properties = new PulsestreamKafkaProperties();
        properties.getProducer().getProperties().put("max.in.flight.requests.per.connection", "5");
        properties.getProducer().getProperties().put("partitioner.ignore.keys", "true");
        properties.getProducer().getProperties().put("partitioner.class", "custom.Partitioner");
        JsonMapper jsonMapper = JsonMapper.builder()
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();

        ProducerFactory<String, TelemetryEvent> producerFactory =
                configuration.telemetryProducerFactory(properties, jsonMapper);

        assertThat(producerFactory).isInstanceOf(DefaultKafkaProducerFactory.class);

        @SuppressWarnings("unchecked")
        DefaultKafkaProducerFactory<String, TelemetryEvent> defaultProducerFactory =
                (DefaultKafkaProducerFactory<String, TelemetryEvent>) producerFactory;

        assertThat(defaultProducerFactory.getConfigurationProperties())
                .containsEntry(org.apache.kafka.clients.producer.ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 1)
                .containsEntry(org.apache.kafka.clients.producer.ProducerConfig.PARTITIONER_IGNORE_KEYS_CONFIG, false)
                .doesNotContainKey(org.apache.kafka.clients.producer.ProducerConfig.PARTITIONER_CLASS_CONFIG);

        byte[] payload = defaultProducerFactory.getValueSerializer().serialize(
                properties.getTopics().getRaw(),
                new TelemetryEvent(
                        "evt-001",
                        "factory-01",
                        "telemetry.reading",
                        Instant.parse("2026-03-31T12:00:00Z"),
                        "sensor-gateway",
                        "1.0",
                        new TelemetryPayload(
                                "sensor-1042",
                                "temperature-sensor",
                                "temperature",
                                new BigDecimal("28.4"),
                                "C",
                                "zone-a"
                        )
                )
        );

        assertThat(new String(payload, StandardCharsets.UTF_8))
                .contains("\"timestamp\":\"2026-03-31T12:00:00Z\"");
    }
}
