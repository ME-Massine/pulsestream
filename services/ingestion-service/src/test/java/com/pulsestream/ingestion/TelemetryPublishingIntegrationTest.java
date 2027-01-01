package com.pulsestream.ingestion;

import java.util.Map;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Publishes through the shipped configuration. The producer is created on the first publish, so a setting
 * that Kafka rejects leaves startup and the health probes green while every request fails.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@EmbeddedKafka(partitions = 1, topics = {"telemetry.events.raw", "telemetry.events.dlq"},
        bootstrapServersProperty = "pulsestream.kafka.bootstrap-servers")
class TelemetryPublishingIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private EmbeddedKafkaBroker broker;

    @Test
    @DisplayName("should deliver an accepted HTTP event to the raw topic")
    void shouldDeliverAcceptedEventToRawTopic() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String body = """
                {"eventId": "evt-publish-001", "tenantId": "factory-01", "eventType": "telemetry.reading",
                 "timestamp": "2026-03-31T12:00:00Z", "source": "sensor-gateway", "version": "1.0",
                 "payload": {"deviceId": "sensor-1042", "deviceType": "temperature-sensor",
                             "metric": "temperature", "value": 28.4, "unit": "C", "location": "zone-a"}}
                """;

        var response = restTemplate.postForEntity("/api/v1/events", new HttpEntity<>(body, headers), String.class);

        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.ACCEPTED);
        Map<String, Object> consumerProperties = KafkaTestUtils.consumerProps(broker, "publishing-test", false);
        try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<>(
                consumerProperties, new StringDeserializer(), new StringDeserializer()).createConsumer()) {
            broker.consumeFromAnEmbeddedTopic(consumer, "telemetry.events.raw");
            ConsumerRecord<String, String> record =
                    KafkaTestUtils.getSingleRecord(consumer, "telemetry.events.raw");
            assertThat(record.value()).contains("\"eventId\":\"evt-publish-001\"");
        }
    }
}
