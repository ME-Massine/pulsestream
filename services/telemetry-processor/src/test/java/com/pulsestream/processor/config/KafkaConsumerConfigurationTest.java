package com.pulsestream.processor.config;

import com.pulsestream.processor.model.DeadLetterEvent;
import com.pulsestream.processor.service.DlqReplaySession;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.config.types.Password;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.kafka.support.serializer.JacksonJsonDeserializer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaConsumerConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfiguration.class)
            .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(DlqReplaySession.class)
            .withPropertyValues(
                    "pulsestream.kafka.bootstrap-servers=localhost:9092",
                    "pulsestream.kafka.consumer.group-id=telemetry-processor",
                    "pulsestream.kafka.consumer.key-deserializer=org.apache.kafka.common.serialization.StringDeserializer",
                    "pulsestream.kafka.consumer.value-deserializer=org.springframework.kafka.support.serializer.JacksonJsonDeserializer",
                    "pulsestream.kafka.consumer.auto-offset-reset=earliest",
                    "pulsestream.kafka.consumer.concurrency=2",
                    "pulsestream.kafka.consumer.properties.enable.auto.commit=true",
                    "pulsestream.kafka.consumer.properties.spring.json.trusted.packages=com.pulsestream.processor.dto",
                    "pulsestream.kafka.consumer.properties.spring.json.use.type.headers=false",
                    "pulsestream.kafka.topics.raw=telemetry.events.raw",
                    "pulsestream.kafka.consumer.dlq-group-id=telemetry-processor-dlq-replay",
                    "pulsestream.kafka.topics.dlq=telemetry.events.dlq"
            );

    @Test
    void appliesTheSameSecuritySettingsToRawReplayAndOutboxClients() {
        contextRunner.withPropertyValues(
                "pulsestream.kafka.security.protocol=SASL_SSL",
                "pulsestream.kafka.security.sasl-jaas-config=synthetic JAAS",
                "pulsestream.kafka.security.truststore-location=/etc/kafka/ca.crt"
        ).run(context -> {
            var properties = context.getBean(TelemetryProcessorKafkaProperties.class);
            var producers = new KafkaProducerConfiguration();
            for (var client : List.of(
                    context.getBean("telemetryConsumerFactory", ConsumerFactory.class).getConfigurationProperties(),
                    context.getBean("dlqConsumerFactory", ConsumerFactory.class).getConfigurationProperties(),
                    producers.telemetryProducerFactory(properties, JsonMapper.builder().build()).getConfigurationProperties(),
                    producers.outboxProducerFactory(properties).getConfigurationProperties()
            )) {
                assertThat(client)
                        .containsEntry("security.protocol", "SASL_SSL")
                        .containsEntry("sasl.mechanism", "SCRAM-SHA-512")
                        .containsEntry("sasl.jaas.config", new Password("synthetic JAAS"))
                        .containsEntry("ssl.truststore.type", "PEM")
                        .containsEntry("ssl.truststore.location", "/etc/kafka/ca.crt")
                        .containsEntry("ssl.endpoint.identification.algorithm", "https");
            }
        });
    }

    @Test
    void retriesKafkaAuthenticationErrorsOnBothListeners() {
        contextRunner.run(context -> assertAuthRetryInterval(context, Duration.ofSeconds(10)));
        contextRunner.withPropertyValues("pulsestream.kafka.consumer.auth-exception-retry-interval=3s")
                .run(context -> assertAuthRetryInterval(context, Duration.ofSeconds(3)));
    }

    private static void assertAuthRetryInterval(ApplicationContext context, Duration expected) {
        for (var name : List.of("telemetryKafkaListenerContainerFactory", "dlqKafkaListenerContainerFactory")) {
            assertThat(context.getBean(name, ConcurrentKafkaListenerContainerFactory.class)
                    .getContainerProperties().getAuthExceptionRetryInterval()).isEqualTo(expected);
        }
    }

    @Test
    void shouldCreateKafkaConsumerInfrastructureForRawTelemetryTopic() {
        contextRunner.run(context -> {
            assertThat(context).hasBean("telemetryConsumerFactory");
            assertThat(context).hasBean("telemetryKafkaListenerContainerFactory");

            TelemetryProcessorKafkaProperties properties =
                    context.getBean(TelemetryProcessorKafkaProperties.class);

            assertThat(properties.getTopics().getRaw()).isEqualTo("telemetry.events.raw");
            assertThat(properties.getConsumer().getGroupId()).isEqualTo("telemetry-processor");
            assertThat(properties.getConsumer().getConcurrency()).isEqualTo(2);

            ConsumerFactory<?, ?> consumerFactory =
                    (ConsumerFactory<?, ?>) context.getBean("telemetryConsumerFactory");

            assertThat(consumerFactory.getConfigurationProperties())
                    .containsEntry(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:9092")
                    .containsEntry(ConsumerConfig.GROUP_ID_CONFIG, "telemetry-processor")
                    .containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                    .containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
                    .containsEntry(JacksonJsonDeserializer.VALUE_DEFAULT_TYPE, "com.pulsestream.processor.model.TelemetryEvent");
            var factory = (org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory<?, ?>)
                    context.getBean("telemetryKafkaListenerContainerFactory");
            assertThat(factory.getContainerProperties().getAckMode())
                    .isEqualTo(org.springframework.kafka.listener.ContainerProperties.AckMode.RECORD);
            assertThat(factory.getContainerProperties().isSyncCommits()).isTrue();
        });
    }

    @Test
    void shouldCreateKafkaConsumerInfrastructureForDlqTopicWithItsOwnGroupAndType() {
        contextRunner.run(context -> {
            assertThat(context).hasBean("dlqConsumerFactory");
            assertThat(context).hasBean("dlqKafkaListenerContainerFactory");

            TelemetryProcessorKafkaProperties properties =
                    context.getBean(TelemetryProcessorKafkaProperties.class);

            assertThat(properties.getTopics().getDlq()).isEqualTo("telemetry.events.dlq");
            assertThat(properties.getConsumer().getDlqGroupId()).isEqualTo("telemetry-processor-dlq-replay");
            var factory = context.getBean("dlqKafkaListenerContainerFactory",
                    org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory.class);
            assertThat(factory.getContainerProperties().getAckMode())
                    .isEqualTo(org.springframework.kafka.listener.ContainerProperties.AckMode.RECORD);
            assertThat(factory.getContainerProperties().isSyncCommits()).isTrue();


            ConsumerFactory<?, ?> dlqConsumerFactory =
                    (ConsumerFactory<?, ?>) context.getBean("dlqConsumerFactory");

            assertThat(dlqConsumerFactory.getConfigurationProperties())
                    .containsEntry(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:9092")
                    .containsEntry(ConsumerConfig.GROUP_ID_CONFIG, "telemetry-processor-dlq-replay")
                    .containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
                    .containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                    .containsEntry(JacksonJsonDeserializer.VALUE_DEFAULT_TYPE, "com.pulsestream.processor.model.DeadLetterEvent");
        });
    }

    @Test
    void shouldDeserializeProducerShapedJsonIntoDeadLetterEvent() {
        contextRunner.run(context -> {
            ConsumerFactory<?, ?> dlqConsumerFactory =
                    (ConsumerFactory<?, ?>) context.getBean("dlqConsumerFactory");

            // JSON exactly as the ingestion-service / telemetry-processor DLQ producers
            // serialize the shared DeadLetterEvent envelope (no type headers).
            String producerJson = """
                    {
                      "event": {
                        "eventId": "evt-001",
                        "tenantId": "factory-01",
                        "eventType": "telemetry.reading",
                        "timestamp": "2026-03-31T12:00:00Z",
                        "source": "sensor-gateway",
                        "version": "1.0",
                        "payload": {
                          "deviceId": "sensor-1042",
                          "deviceType": "temperature-sensor",
                          "metric": "temperature",
                          "value": 28.4,
                          "unit": "C",
                          "location": "zone-a"
                        }
                      },
                      "errorMessage": "normalization exploded",
                      "sourceService": "ingestion-service",
                      "failedAt": "2026-04-01T09:30:00Z"
                    }
                    """;

            try (JacksonJsonDeserializer<?> deserializer = new JacksonJsonDeserializer<>()) {
                deserializer.configure(dlqConsumerFactory.getConfigurationProperties(), false);

                Object deserialized = deserializer.deserialize(
                        "telemetry.events.dlq",
                        producerJson.getBytes(StandardCharsets.UTF_8)
                );

                assertThat(deserialized).isInstanceOf(DeadLetterEvent.class);

                DeadLetterEvent deadLetterEvent = (DeadLetterEvent) deserialized;
                assertThat(deadLetterEvent.errorMessage()).isEqualTo("normalization exploded");
                assertThat(deadLetterEvent.sourceService()).isEqualTo("ingestion-service");
                assertThat(deadLetterEvent.failedAt()).isEqualTo(Instant.parse("2026-04-01T09:30:00Z"));
                assertThat(deadLetterEvent.event().eventId()).isEqualTo("evt-001");
                assertThat(deadLetterEvent.event().tenantId()).isEqualTo("factory-01");
                assertThat(deadLetterEvent.event().timestamp()).isEqualTo(Instant.parse("2026-03-31T12:00:00Z"));
                assertThat(deadLetterEvent.event().payload().deviceId()).isEqualTo("sensor-1042");
                assertThat(deadLetterEvent.event().payload().value()).isEqualByComparingTo(new BigDecimal("28.4"));
            }
        });
    }

    @EnableConfigurationProperties(TelemetryProcessorKafkaProperties.class)
    static class TestConfiguration extends KafkaConsumerConfiguration {
    }
}
