package com.pulsestream.processor.service;

import com.pulsestream.processor.config.*;
import com.pulsestream.processor.consumer.TelemetryEventConsumer;
import com.pulsestream.processor.model.*;
import com.pulsestream.processor.repository.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.kafka.core.*;
import org.springframework.kafka.listener.*;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Mandatory real PostgreSQL and Kafka checks for durable outcomes and ambiguous sends. */
@Testcontainers
class DeliveryIntegrationTest {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");
    private static EmbeddedKafkaKraftBroker broker;
    private static DefaultKafkaProducerFactory<String, String> producer;
    private static org.springframework.context.annotation.AnnotationConfigApplicationContext producerContext;
    private static JdbcTemplate jdbc;
    private static JdbcTransactionManager manager;
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private TelemetryProcessorKafkaProperties properties;
    private SimpleMeterRegistry metrics;
    private DeliveryOutbox outbox;
    private TelemetryDeliveryService delivery;
    private KafkaTemplate<String, String> kafka;
    private String raw;

    @BeforeAll static void start() {
        var ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(ds);
        manager = new JdbcTransactionManager(ds);
        Flyway.configure().dataSource(ds).defaultSchema("pulsestream_migrations").load().migrate();
        broker = new EmbeddedKafkaKraftBroker(1, 1, "telemetry.events.processed", "telemetry.events.anomalies", "telemetry.events.dlq");
        broker.afterPropertiesSet();
        producerContext = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        var kafkaProperties = new TelemetryProcessorKafkaProperties();
        kafkaProperties.setBootstrapServers(broker.getBrokersAsString());
        producerContext.registerBean(TelemetryProcessorKafkaProperties.class, () -> kafkaProperties);
        producerContext.registerBean(JsonMapper.class, () -> JsonMapper.builder().build());
        producerContext.register(KafkaProducerConfiguration.class);
        producerContext.refresh();
        @SuppressWarnings("unchecked") var configured = (DefaultKafkaProducerFactory<String, String>)
                producerContext.getBean("outboxProducerFactory", DefaultKafkaProducerFactory.class);
        producer = configured;
    }

    @AfterAll static void stop() {
        if (producerContext != null) producerContext.close();
        if (broker != null) broker.destroy();
    }

    @BeforeEach void clean() {
        jdbc.execute("DROP TRIGGER IF EXISTS fail_marker ON platform.delivery_outbox");
        jdbc.execute("DROP TRIGGER IF EXISTS fail_enqueue ON platform.delivery_outbox");
        jdbc.execute("DROP TRIGGER IF EXISTS fail_commit ON platform.delivery_outbox");
        jdbc.execute("TRUNCATE platform.delivery_outbox, platform.processing_receipts, platform.processed_telemetry, platform.anomalies, "
                + "platform.event_classifications, platform.anomaly_decisions, platform.anomaly_reading_state, platform.anomaly_partition_state RESTART IDENTITY");
        raw = "delivery-" + UUID.randomUUID();
        properties = new TelemetryProcessorKafkaProperties();
        properties.setBootstrapServers(broker.getBrokersAsString());
        properties.getTopics().setRaw(raw);
        metrics = new SimpleMeterRegistry();
        outbox = spy(new DeliveryOutbox(jdbc));
        kafka = new KafkaTemplate<>(producer);
        delivery = service(outbox, mapper);
    }

    private TelemetryDeliveryService service(DeliveryOutbox writer, ObjectMapper json) {
        var normalizer = new TelemetryNormalizationService();
        var state = new AnomalyStateService(jdbc, manager, AnomalyDetectionProperties.defaults(), new TelemetryAnomalyDetectionService());
        var named = new NamedParameterJdbcTemplate(jdbc);
        return new TelemetryDeliveryService(manager, writer, normalizer, state, properties, json,
                new ClassificationCoordinator(jdbc,
                    new TelemetryProcessingService(new ProcessedTelemetryPersistenceService(new ProcessedTelemetryWriteRepository(named))),
                    new AnomalyProcessingService(new AnomalyPersistenceService(new AnomalyRepository(named, mapper), metrics)), writer, properties, json), metrics);
    }

    private OutboxDispatcher dispatcher(KafkaTemplate<String, String> sender) {
        return new OutboxDispatcher(jdbc, manager, sender, properties, metrics);
    }

    @Test void allClassificationTransitionsAndIdenticalReplaysConverge() {
        delivery.consume(record(0, "transition", "20"));
        replay(1, "transition", "21"); // normal -> normal
        assertRevision("transition", 2, "NORMAL");
        replay(2, "transition", "21.0000");
        assertRevision("transition", 2, "NORMAL");
        replay(3, "transition", "100"); // normal -> anomaly
        assertRevision("transition", 3, "ANOMALY");
        assertThat(count("processed_telemetry")).isZero();
        replay(4, "transition", "101"); // anomaly -> anomaly
        assertRevision("transition", 4, "ANOMALY");
        replay(5, "transition", "101");
        assertRevision("transition", 4, "ANOMALY");
        replay(6, "transition", "20"); // anomaly -> normal
        assertRevision("transition", 5, "NORMAL");
        assertThat(count("anomalies")).isZero();
        assertThat(count("delivery_outbox")).isEqualTo(7);
        assertThat(metrics.get("pulsestream.events.processed").tag("classification", "normal").counter().count()).isEqualTo(3);
        assertThat(metrics.get("pulsestream.events.processed").tag("classification", "anomalous").counter().count()).isEqualTo(2);
        assertThat(metrics.get("pulsestream.processing.duration").tag("outcome", "duplicate").timer().count()).isEqualTo(2);
        for (var row : jdbc.queryForList("SELECT destination, payload FROM platform.delivery_outbox")) {
            String schema = row.get("destination").toString().endsWith("anomalies") ? "anomaly" : "processed";
            com.pulsestream.processor.contract.ContractAssertions.valid("schemas/" + schema + "/v2.schema.json", row.get("payload").toString());
        }
        var pair = jdbc.queryForList("SELECT message_sequence, payload FROM platform.delivery_outbox WHERE source_offset = 3 ORDER BY message_sequence");
        assertThat(pair).hasSize(2);
        assertThat(pair.getFirst().get("payload").toString()).contains("RETRACT");
        assertThat(pair.getLast().get("payload").toString()).contains("UPSERT");
        // A consumer of both topics must accept the equal-revision pair in either order.
        long watermark = 0;
        String active = null;
        tools.jackson.databind.JsonNode selected = null;
        var publications = jdbc.queryForList("SELECT payload FROM platform.delivery_outbox ORDER BY source_offset, message_sequence", String.class);
        var reversed = new ArrayList<>(publications.reversed());
        reversed.addAll(publications); // duplicates and obsolete deliveries
        for (String json : reversed) {
            var message = mapper.readTree(json);
            long revision = message.path("classificationRevision").asLong();
            if (revision < watermark) continue;
            if (revision > watermark) {
                selected = null;
                active = message.path("classification").asText();
                watermark = revision;
            }
            if (message.path("operation").asText().equals("UPSERT")) selected = message;
        }
        assertThat(watermark).isEqualTo(5);
        assertThat(active).isEqualTo("NORMAL");
        assertThat(selected.path("payload").path("value").asInt()).isEqualTo(20);
        dispatcher(kafka).dispatch();
        assertThat(pending()).isZero();
    }

    @Test void failedSecondPublicationRollsBackEntireTransitionThenRecovers() {
        delivery.consume(record(0, "rollback", "20"));
        doThrow(new DataAccessResourceFailureException("second intent failed")).when(outbox)
                .enqueue(anyLong(), eq(1), anyString(), anyString(), anyString());
        assertThatThrownBy(() -> replay(1, "rollback", "100")).isInstanceOf(DataAccessResourceFailureException.class);
        assertRevision("rollback", 1, "NORMAL");
        assertThat(count("processed_telemetry")).isEqualTo(1);
        assertThat(count("anomalies")).isZero();
        assertThat(count("delivery_outbox")).isEqualTo(1);
        delivery = service(new DeliveryOutbox(jdbc), mapper);
        replay(1, "rollback", "100");
        assertRevision("rollback", 2, "ANOMALY");
        assertThat(count("delivery_outbox")).isEqualTo(3);
    }

    @Test void identicalRawReplayCanChangeClassificationWhenBaselineChanges() {
        delivery.consume(record(0, "baseline-sensitive", "20"));
        delivery.consume(record(1, "baseline-update", "100"));
        var headers = new RecordHeaders().add(ReplayHeaders.REPLAY, "true".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        delivery.consume(record(2, record(2, "baseline-sensitive", "20").value(), headers));
        assertRevision("baseline-sensitive", 2, "ANOMALY");
        delivery.consume(record(3, record(3, "baseline-sensitive", "20").value(), headers));
        assertRevision("baseline-sensitive", 3, "NORMAL");
    }

    @Test void failureBetweenTransitionMessagesRetriesOnlyRemainingIntent() {
        delivery.consume(record(0, "partial-send", "20"));
        dispatcher(kafka).dispatch();
        replay(1, "partial-send", "100");
        var partial = sender(CompletableFuture.completedFuture(null));
        when(partial.send(eq("telemetry.events.anomalies"), anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));
        dispatcher(partial).dispatch();
        assertThat(pending()).isEqualTo(1);
        assertRevision("partial-send", 2, "ANOMALY");
        assertThat(count("processed_telemetry")).isZero();
        due();
        dispatcher(kafka).dispatch();
        assertThat(pending()).isZero();
        assertThat(read("telemetry.events.anomalies", "partial-send", 1).getFirst()).contains("UPSERT");
    }

    @Test void unresolvedLegacyConflictResolvesFromTheFirstRecord() {
        delivery.consume(record(0, "unresolved", "20"));
        jdbc.execute("""
                INSERT INTO platform.anomalies (event_id, tenant_id, timestamp, device_id, metric, value, anomaly_type, severity)
                VALUES ('unresolved', 'tenant', now(), 'device', 'temperature', 100, 'rule_violation', 'WARNING');
                UPDATE platform.event_classifications SET classification = 'UNRESOLVED', revision = 0, result = NULL WHERE event_id = 'unresolved';
                """);
        delivery.consume(record(1, "unresolved", "20"));
        assertRevision("unresolved", 1, "NORMAL");
        assertThat(count("anomalies")).isZero();
        assertThat(count("delivery_outbox")).isEqualTo(3);
    }

    @Test void concurrentReplaysAcrossPartitionsSerializeOneActiveResult() throws Exception {
        delivery.consume(record(0, "concurrent-result", "20"));
        var headers = new RecordHeaders().add(ReplayHeaders.REPLAY, "true".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var first = record(1, record(1, "concurrent-result", "100").value(), headers);
        var second = new ConsumerRecord<String, TelemetryEvent>(raw, 1, 0, 1002, TimestampType.CREATE_TIME, 0, 0,
                first.key(), record(0, "concurrent-result", "21").value(), headers, Optional.empty());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> delivery.consume(first));
            var b = executor.submit(() -> delivery.consume(second));
            a.get(15, TimeUnit.SECONDS);
            b.get(15, TimeUnit.SECONDS);
        }
        assertThat(count("processed_telemetry") + count("anomalies")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT revision FROM platform.event_classifications", Long.class)).isEqualTo(3);
    }

    @Test void ordinaryDuplicateCannotCrossClassificationBoundary() {
        delivery.consume(record(0, "first-wins", "20"));
        delivery.consume(record(1, "first-wins", "100"));
        assertRevision("first-wins", 1, "NORMAL");
        assertThat(count("anomalies")).isZero();
        assertThat(count("delivery_outbox")).isEqualTo(1);
    }

    @Test void sameEventRevisionsAreDeliveredInCommitOrderAcrossPartitions() {
        delivery.consume(record(0, "ordered", "20"));
        var headers = new RecordHeaders().add(ReplayHeaders.REPLAY, "true".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var first = record(1, "ordered", "100");
        // The replay arrives on another source partition, so only the event key orders it after revision 1.
        delivery.consume(new ConsumerRecord<String, TelemetryEvent>(raw, 1, 0, 1002, TimestampType.CREATE_TIME, 0, 0,
                first.key(), first.value(), headers, Optional.empty()));
        assertRevision("ordered", 2, "ANOMALY");
        jdbc.update("""
                UPDATE platform.delivery_outbox SET next_attempt_at = now() + interval '1 hour'
                WHERE source_partition = 0
                """);
        var successful = sender(CompletableFuture.completedFuture(null));
        dispatcher(successful).dispatch();
        verify(successful, never()).send(anyString(), anyString(), anyString());
        assertThat(pending()).isEqualTo(3);

        due();
        var dispatcher = dispatcher(successful);
        dispatcher.dispatch(); // Delivers the first partition; the second waits for it within the same poll.
        dispatcher.dispatch();
        var order = inOrder(successful);
        order.verify(successful).send(eq("telemetry.events.processed"), eq("ordered"), contains("\"classificationRevision\":1"));
        order.verify(successful).send(eq("telemetry.events.processed"), eq("ordered"), contains("RETRACT"));
        order.verify(successful).send(eq("telemetry.events.anomalies"), eq("ordered"), contains("\"classificationRevision\":2"));
        assertThat(pending()).isZero();
    }

    @Test void reclassificationWithoutAnObsoleteProjectionPublishesNoRetraction() {
        delivery.consume(record(0, "single", "20"));
        // A legacy event with a single projection and no resolved classification.
        jdbc.execute("UPDATE platform.event_classifications SET classification = 'UNRESOLVED', revision = 0, result = NULL WHERE event_id = 'single'");
        jdbc.execute("DELETE FROM platform.delivery_outbox");
        replay(1, "single", "20");
        assertRevision("single", 1, "NORMAL");
        assertThat(count("delivery_outbox")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payload FROM platform.delivery_outbox", String.class)).contains("UPSERT");
    }

    @Test void reclassificationRetractsEvenWhenTheObsoleteProjectionRowWasLost() {
        delivery.consume(record(0, "lost", "100"));
        assertRevision("lost", 1, "ANOMALY");
        jdbc.execute("DELETE FROM platform.anomalies WHERE event_id = 'lost'");
        jdbc.execute("DELETE FROM platform.delivery_outbox");
        replay(1, "lost", "20");
        assertRevision("lost", 2, "NORMAL");
        var rows = jdbc.queryForList("SELECT destination, payload FROM platform.delivery_outbox ORDER BY id");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("destination")).isEqualTo("telemetry.events.anomalies");
        assertThat(rows.get(0).get("payload").toString()).contains("RETRACT");
    }

    @Test void replayOfMigratedProjectionsKeepsTheRevision() throws Exception {
        long base = 100;
        for (String[] legacy : new String[][] {{"20", null}, {"100", "anomaly"}}) {
            base += 10;
            String id = "migrated-" + (legacy[1] == null ? "normal" : "anomaly");
            jdbc.execute("DELETE FROM platform.anomaly_reading_state");
            delivery.consume(record(base, id, legacy[0]));
            jdbc.execute("DELETE FROM platform.event_classifications");
            jdbc.execute("DELETE FROM platform.delivery_outbox");
            backfill();
            assertRevision(id, 1, legacy[1] == null ? "NORMAL" : "ANOMALY");
            String before = jdbc.queryForObject("SELECT result::text FROM platform.event_classifications WHERE event_id = ?", String.class, id);
            replay(base + 1, id, legacy[0]);
            String after = jdbc.queryForObject("SELECT result::text FROM platform.event_classifications WHERE event_id = ?", String.class, id);
            assertThat(after).as("migrated vs replayed result").isEqualTo(before);
            assertRevision(id, 1, legacy[1] == null ? "NORMAL" : "ANOMALY");
            assertThat(count("delivery_outbox")).isZero();
        }
    }

    @Test void replayOfMigratedProjectionWithMissingOptionalFieldsKeepsTheRevision() throws Exception {
        var payload = new TelemetryPayload("device", null, "temperature", new BigDecimal("100"), null, null);
        var event = new TelemetryEvent("sparse", "tenant", "telemetry.reading", Instant.parse("2026-01-01T00:00:00Z"), "test", "1.0", payload);
        delivery.consume(record(0, event, new RecordHeaders()));
        jdbc.execute("DELETE FROM platform.event_classifications");
        jdbc.execute("DELETE FROM platform.delivery_outbox");
        backfill();
        assertRevision("sparse", 1, "ANOMALY");
        var headers = new RecordHeaders().add(ReplayHeaders.REPLAY, "true".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.execute("DELETE FROM platform.anomaly_reading_state");
        delivery.consume(record(1, event, headers));
        assertRevision("sparse", 1, "ANOMALY");
        assertThat(count("delivery_outbox")).isZero();
    }

    /** Runs the migration's own backfill statement against the current projections. */
    private void backfill() throws Exception {
        String sql;
        try (var in = getClass().getResourceAsStream("/db/migration/V6__authoritative_classifications.sql")) {
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        int start = sql.indexOf("INSERT INTO platform.event_classifications");
        int end = sql.indexOf("GROUP BY event_id;", start) + "GROUP BY event_id".length();
        jdbc.execute(sql.substring(start, end));
    }

    @Test void changedReplayResetsLegacyAnomalyMetadataAndUnchangedReplayKeepsIt() throws Exception {
        jdbc.execute("DELETE FROM platform.anomaly_reading_state");
        delivery.consume(record(0, "legacy-meta", "100"));
        jdbc.execute("DELETE FROM platform.event_classifications");
        backfill();
        jdbc.execute("UPDATE platform.anomalies SET threshold = 40, anomaly_type = 'threshold' WHERE event_id = 'legacy-meta'");
        replay(1, "legacy-meta", "100"); // Same result: the legacy row is not rewritten.
        assertRevision("legacy-meta", 1, "ANOMALY");
        assertThat(jdbc.queryForObject("SELECT anomaly_type FROM platform.anomalies", String.class)).isEqualTo("threshold");
        assertThat(jdbc.queryForObject("SELECT threshold FROM platform.anomalies", BigDecimal.class)).isEqualByComparingTo("40");
        replay(2, "legacy-meta", "105"); // New result: the row describes the new detection only.
        assertRevision("legacy-meta", 2, "ANOMALY");
        assertThat(jdbc.queryForObject("SELECT anomaly_type FROM platform.anomalies", String.class)).isEqualTo("rule_violation");
        assertThat(jdbc.queryForObject("SELECT threshold FROM platform.anomalies", BigDecimal.class)).isNull();
    }

    @Test void unchangedReplayRestoresALostProjectionWithoutPublishing() {
        delivery.consume(record(0, "restored", "20"));
        var ingested = jdbc.queryForObject("SELECT ingested_at FROM platform.processed_telemetry WHERE event_id = 'restored'", java.sql.Timestamp.class);
        jdbc.execute("DELETE FROM platform.processed_telemetry WHERE event_id = 'restored'");
        int published = count("delivery_outbox");
        replay(1, "restored", "20");
        assertRevision("restored", 1, "NORMAL");
        assertThat(count("processed_telemetry")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT ingested_at FROM platform.processed_telemetry WHERE event_id = 'restored'", java.sql.Timestamp.class))
                .isEqualTo(ingested);
        assertThat(count("delivery_outbox")).isEqualTo(published);
    }

    @Test void ordinaryAnomalyRedeliveryCountsAsDuplicate() {
        delivery.consume(record(0, "dup", "100"));
        delivery.consume(record(1, "dup", "100"));
        assertThat(metrics.counter("pulsestream.anomaly.persistence", "outcome", "duplicate").count()).isEqualTo(1.0);
        assertThat(count("delivery_outbox")).isEqualTo(1);
    }

    @Test void reclassificationKeepsTheFirstIngestionTime() {
        delivery.consume(record(0, "ingested", "20"));
        var first = jdbc.queryForObject("SELECT first_processed_at FROM platform.event_classifications WHERE event_id = 'ingested'", java.sql.Timestamp.class);
        replay(1, "ingested", "100");
        assertThat(jdbc.queryForObject("SELECT ingested_at FROM platform.anomalies WHERE event_id = 'ingested'", java.sql.Timestamp.class))
                .isEqualTo(first);
    }

    @Test void migratedConflictResolvedAsAnomalyKeepsTheEarliestIngestionAcrossTransitions() throws Exception {
        delivery.consume(record(0, "legacy-ingested", "20"));
        jdbc.execute("""
                UPDATE platform.processed_telemetry SET ingested_at = '2025-01-01T00:00:00Z';
                INSERT INTO platform.anomalies (event_id, tenant_id, timestamp, device_id, metric, value,
                    anomaly_type, severity, ingested_at)
                VALUES ('legacy-ingested', 'tenant', '2026-01-01T00:00:00Z', 'device', 'temperature', 100,
                    'rule_violation', 'WARNING', '2026-01-01T00:00:00Z');
                DELETE FROM platform.event_classifications;
                DELETE FROM platform.delivery_outbox;
                """);
        backfill();
        assertRevision("legacy-ingested", 0, "UNRESOLVED");
        var first = jdbc.queryForObject("SELECT first_processed_at FROM platform.event_classifications", java.sql.Timestamp.class);
        var anomalyId = jdbc.queryForObject("SELECT id FROM platform.anomalies", Long.class);
        assertThat(first.toInstant()).isEqualTo(Instant.parse("2025-01-01T00:00:00Z"));

        replay(1, "legacy-ingested", "100");
        assertRevision("legacy-ingested", 1, "ANOMALY");
        assertThat(count("processed_telemetry")).isZero();
        assertThat(jdbc.queryForObject("SELECT id FROM platform.anomalies", Long.class)).isEqualTo(anomalyId);
        assertThat(jdbc.queryForObject("SELECT ingested_at FROM platform.anomalies", java.sql.Timestamp.class)).isEqualTo(first);
        replay(2, "legacy-ingested", "105");
        assertRevision("legacy-ingested", 2, "ANOMALY");
        assertThat(jdbc.queryForObject("SELECT ingested_at FROM platform.anomalies", java.sql.Timestamp.class)).isEqualTo(first);
        replay(3, "legacy-ingested", "20");
        assertRevision("legacy-ingested", 3, "NORMAL");
        assertThat(count("anomalies")).isZero();
        assertThat(jdbc.queryForObject("SELECT ingested_at FROM platform.processed_telemetry", java.sql.Timestamp.class)).isEqualTo(first);
    }

    @ParameterizedTest
    @CsvSource({
            "20, NORMAL, processed_telemetry, 2026-01-01T00:00:00.123456Z",
            "100, ANOMALY, anomalies, 2026-01-01T00:00:00.123456Z",
            "20, NORMAL, processed_telemetry, 1969-12-31T23:59:59.123456Z",
            "100, ANOMALY, anomalies, 1969-12-31T23:59:59.123456Z"
    })
    void timestampLessReplayRestoresMigratedProjectionFromSemanticTime(String value, String classification,
            String table, String timestamp) throws Exception {
        var input = record(0, "legacy-time", value).value();
        var event = new TelemetryEvent(input.eventId(), input.tenantId(), input.eventType(), null,
                input.source(), input.version(), input.payload());
        delivery.consume(record(0, event, new RecordHeaders()));
        Instant eventTime = Instant.parse(timestamp);
        jdbc.update("UPDATE platform." + table + " SET timestamp = ?, ingested_at = '2025-01-01T00:00:00Z'",
                java.sql.Timestamp.from(eventTime));
        jdbc.execute("DELETE FROM platform.event_classifications");
        jdbc.execute("DELETE FROM platform.delivery_outbox");
        backfill();
        var original = jdbc.queryForMap("SELECT result, changed_at, first_processed_at FROM platform.event_classifications");
        var headers = new RecordHeaders().add(ReplayHeaders.REPLAY, "true".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (long offset : new long[] {1, 2}) {
            if (offset == 2) jdbc.execute("DELETE FROM platform." + table);
            jdbc.execute("DELETE FROM platform.anomaly_reading_state");
            delivery.consume(record(offset, event, headers));
            assertRevision("legacy-time", 1, classification);
            assertThat(jdbc.queryForMap("SELECT result, changed_at, first_processed_at FROM platform.event_classifications"))
                    .isEqualTo(original);
            assertThat(jdbc.queryForObject("SELECT timestamp FROM platform." + table, java.sql.Timestamp.class).toInstant())
                    .isEqualTo(eventTime);
            assertThat(jdbc.queryForObject("SELECT ingested_at FROM platform." + table, java.sql.Timestamp.class))
                    .isEqualTo(original.get("first_processed_at"));
            assertThat(count("delivery_outbox")).isZero();
        }
    }

    @Test void replayOfSubMicrosecondEventTimeIsUnchanged() {
        var payload = new TelemetryPayload("device", "sensor", "temperature", new BigDecimal("20"), "c", "room");
        var event = new TelemetryEvent("nanos", "tenant", "telemetry.reading", Instant.parse("2026-01-01T00:00:00.123456789Z"), "test", "1.0", payload);
        delivery.consume(record(0, event, new RecordHeaders()));
        var headers = new RecordHeaders().add(ReplayHeaders.REPLAY, "true".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        delivery.consume(record(1, event, headers));
        assertRevision("nanos", 1, "NORMAL");
    }

    private void replay(long offset, String id, String value) {
        // Start without a deviation baseline to isolate classification replacement from the detector algorithm.
        jdbc.execute("DELETE FROM platform.anomaly_reading_state");
        var headers = new RecordHeaders().add(ReplayHeaders.REPLAY, "true".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        delivery.consume(record(offset, record(offset, id, value).value(), headers));
    }

    private void assertRevision(String id, long revision, String classification) {
        var row = jdbc.queryForMap("SELECT revision, classification FROM platform.event_classifications WHERE event_id = ?", id);
        assertThat(((Number) row.get("revision")).longValue()).isEqualTo(revision);
        assertThat(row.get("classification")).isEqualTo(classification);
    }

    @Test void pendingHeadUsesBoundedIndexLookupWithOneMillionRetainedReceipts() {
        jdbc.update("""
                INSERT INTO platform.processing_receipts
                    (source_topic, source_partition, source_offset, input_hash)
                SELECT ?, 0, n, 'history' FROM generate_series(1, 1000000) n
                """, raw);
        jdbc.execute("""
                INSERT INTO platform.delivery_outbox
                    (receipt_id, destination, message_key, payload, source_topic, source_partition, source_offset, delivered_at)
                SELECT id, 'telemetry.events.processed', 'history', source_offset::text,
                    source_topic, source_partition, source_offset,
                    CASE WHEN source_offset <= 900000 THEN now() ELSE NULL END
                FROM platform.processing_receipts
                """);
        jdbc.execute("ANALYZE platform.processing_receipts");
        jdbc.execute("ANALYZE platform.delivery_outbox");

        String explanation = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) "
                + OutboxDispatcher.PENDING_HEAD_SQL, String.class, raw, 0);
        var plan = mapper.readTree(explanation).get(0).get("Plan");
        assertThat(explanation).contains("delivery_outbox_pending_source_idx").doesNotContain("processing_receipts");
        assertThat(plan.get("Actual Rows").asInt()).isEqualTo(1);
        assertThat(plan.get("Shared Hit Blocks").asInt() + plan.get("Shared Read Blocks").asInt()).isLessThan(100);

        var successful = sender(CompletableFuture.completedFuture(null));
        dispatcher(successful).dispatch();
        var ordered = inOrder(successful);
        for (int offset = 900001; offset <= 900100; offset++) {
            ordered.verify(successful).send("telemetry.events.processed", "history", Integer.toString(offset));
        }
        ordered.verifyNoMoreInteractions();
        assertThat(pending()).isEqualTo(99900);
    }

    @Test void pendingDeliveryUsesSourceOffsetOrderRatherThanReceiptInsertionOrder() {
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(status -> {
            outbox.enqueue(outbox.begin(record(2, "later", "20")), "telemetry.events.processed", "order", "later");
            outbox.enqueue(outbox.begin(record(1, "earlier", "20")), "telemetry.events.processed", "order", "earlier");
        });
        var successful = sender(CompletableFuture.completedFuture(null));
        dispatcher(successful).dispatch();
        var ordered = inOrder(successful);
        ordered.verify(successful).send("telemetry.events.processed", "order", "earlier");
        ordered.verify(successful).send("telemetry.events.processed", "order", "later");
        assertThat(pending()).isZero();
    }

    @Test void enqueueWithoutAReceiptFailsRatherThanSilentlyDroppingThePublication() {
        assertThatThrownBy(() -> outbox.enqueue(999, "telemetry.events.processed", "missing", "payload"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(count("delivery_outbox")).isZero();
    }

    @Test void normalAndAnomalyCommitBeforeKafkaAndRestartDispatchesStoredPayloads() {
        delivery.consume(record(0, "normal", "20"));
        delivery.consume(record(1, "anomaly", "100"));
        assertThat(count("processed_telemetry")).isEqualTo(1);
        assertThat(count("anomalies")).isEqualTo(1);
        assertThat(count("delivery_outbox")).isEqualTo(2);
        assertThat(metrics.get("pulsestream.anomaly.persistence").tag("outcome", "success").counter().count()).isEqualTo(1);
        var restarted = service(new DeliveryOutbox(jdbc), mapper);
        restarted.consume(record(0, "normal", "20"));
        dispatcher(kafka).dispatch();
        assertThat(pending()).isZero();
        for (var row : jdbc.queryForList("SELECT destination, payload FROM platform.delivery_outbox")) {
            String schema = row.get("destination").toString().endsWith("anomalies") ? "anomaly" : "processed";
            com.pulsestream.processor.contract.ContractAssertions.valid("schemas/" + schema + "/v2.schema.json", row.get("payload").toString());
        }
        assertThat(read("telemetry.events.processed", "normal", 1).getFirst()).contains("telemetry.processed");
        assertThat(read("telemetry.events.anomalies", "anomaly", 1).getFirst()).contains("telemetry.anomaly");
    }

    @Test void enqueueFailureRollsBackProjectionReceiptAndDetectionAndDoesNotCountSuccess() {
        doThrow(new DataAccessResourceFailureException("database unavailable")).when(outbox)
                .enqueue(anyLong(), anyString(), any(), anyString());
        assertThatThrownBy(() -> delivery.consume(record(0, "failure", "100")))
                .isInstanceOf(DataAccessResourceFailureException.class);
        for (String table : List.of("anomalies", "processing_receipts", "delivery_outbox", "anomaly_decisions", "anomaly_partition_state")) {
            assertThat(count(table)).as(table).isZero();
        }
        assertThat(metrics.get("pulsestream.anomaly.persistence").tag("outcome", "success").counter().count()).isZero();
        service(new DeliveryOutbox(jdbc), mapper).consume(record(0, "failure", "100"));
        assertThat(pending()).isEqualTo(1);
    }

    @Test void databaseConstraintFailureStopsAndRollsBackInsteadOfBecomingDlq() {
        var original = record(0, "too-long-" + "x".repeat(50), "20");
        assertThatThrownBy(() -> delivery.consume(original)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(count("processing_receipts")).isZero();
        assertThat(count("anomaly_decisions")).isZero();
        assertThat(pending()).isZero();
    }

    @Test void commitFailureRollsBackTheCompleteOutcomeAndRetrySucceeds() {
        jdbc.execute("CREATE OR REPLACE FUNCTION platform.reject_commit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'commit unavailable'; END $$");
        jdbc.execute("CREATE CONSTRAINT TRIGGER fail_commit AFTER INSERT ON platform.delivery_outbox DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION platform.reject_commit()");
        var record = record(0, "commit-failure", "100");
        try {
            assertThatThrownBy(() -> delivery.consume(record)).isInstanceOf(org.springframework.transaction.TransactionException.class);
            for (String table : List.of("anomalies", "processing_receipts", "delivery_outbox", "anomaly_decisions")) {
                assertThat(count(table)).as(table).isZero();
            }
            assertThat(metrics.get("pulsestream.anomaly.persistence").tag("outcome", "success").counter().count()).isZero();
        } finally { jdbc.execute("DROP TRIGGER fail_commit ON platform.delivery_outbox"); }
        delivery.consume(record);
        assertThat(pending()).isEqualTo(1);
    }

    @Test void concurrentRedeliveryCommitsOnlyOneOutcomeAndRejectsChangedHeaders() throws Exception {
        var record = record(0, "racing", "20");
        record.headers().add("nullable", null);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            Callable<Void> attempt = () -> { gate.await(); delivery.consume(record); return null; };
            var a = executor.submit(attempt);
            var b = executor.submit(attempt);
            gate.countDown();
            a.get(15, TimeUnit.SECONDS);
            b.get(15, TimeUnit.SECONDS);
        }
        assertThat(count("processing_receipts")).isEqualTo(1);
        assertThat(pending()).isEqualTo(1);
        assertThat(count("processed_telemetry")).isEqualTo(1);
        record.headers().add(ReplayHeaders.REPLAY, "true".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThatThrownBy(() -> delivery.consume(record)).hasMessageContaining("coordinate changed");
    }

    @Test void failedPartitionDoesNotBlockIndependentPartitionAndInterruptedSendIsRetained() {
        delivery.consume(record(0, "blocked-partition", "20"));
        var other = record(0, "other-partition", "21");
        delivery.consume(new ConsumerRecord<>(raw, 1, 0, other.timestamp(), other.timestampType(), 0, 0,
                other.key(), other.value(), other.headers(), Optional.empty()));
        var sender = sender(CompletableFuture.completedFuture(null));
        when(sender.send(anyString(), eq("blocked-partition"), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("failed partition")));
        dispatcher(sender).dispatch();
        assertThat(pending()).isEqualTo(1);
        verify(sender).send(anyString(), eq("other-partition"), anyString());
        due();
        var interrupted = sender(new CompletableFuture<>());
        Thread.currentThread().interrupt();
        try {
            dispatcher(interrupted).dispatch();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(pending()).isEqualTo(1);
        } finally { Thread.interrupted(); }
    }

    @Test void unavailableDatabaseReportsUnknownBacklogInsteadOfZeroAndInvalidRecordsStop() {
        var unavailable = mock(JdbcTemplate.class);
        when(unavailable.queryForObject(anyString(), eq(Double.class)))
                .thenThrow(new DataAccessResourceFailureException("database offline"));
        var registry = new SimpleMeterRegistry();
        new OutboxDispatcher(unavailable, manager, kafka, properties, registry);
        assertThat(registry.get("pulsestream.delivery.pending").gauge().value()).isNaN();
        assertThatThrownBy(() -> delivery.consume(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> delivery.consume(new ConsumerRecord<>(raw, 0, 0, "key", null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void dlqIsDurableAndCompoundFailuresCannotSilentlyAcknowledge() {
        var event = new TelemetryEvent("invalid", "tenant", "telemetry.reading", Instant.now(), "test", "1.0", null);
        var record = record(0, event, new RecordHeaders());
        delivery.consume(record);
        assertThat(count("processing_receipts")).isEqualTo(1);
        assertThat(count("anomaly_decisions")).isZero();
        assertThat(jdbc.queryForObject("SELECT payload FROM platform.delivery_outbox", String.class))
                .contains("telemetry-processor", "telemetry payload must not be null");
        var failed = sender(CompletableFuture.failedFuture(new IllegalStateException("broker down")));
        dispatcher(failed).dispatch();
        assertThat(pending()).isEqualTo(1);
        delivery.consume(record); // Redelivery cannot enqueue another DLQ envelope.
        assertThat(count("delivery_outbox")).isEqualTo(1);
        due();
        dispatcher(kafka).dispatch();
        assertThat(publications("dlq", "success")).isEqualTo(1);
        var dlqJson = read("telemetry.events.dlq", "invalid", 1).getFirst();
        com.pulsestream.processor.contract.ContractAssertions.valid("schemas/dead-letter/v1.schema.json", dlqJson);

        doThrow(new DataAccessResourceFailureException("DB down too")).when(outbox)
                .enqueue(anyLong(), anyString(), any(), anyString());
        assertThatThrownBy(() -> delivery.consume(record(1, event, new RecordHeaders())))
                .isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(count("processing_receipts")).isEqualTo(1);
        assertThat(metrics.get("pulsestream.raw.events.consumed").counter().count()).isEqualTo(3);
        assertThat(metrics.get("pulsestream.persistence").tag("outcome", "success").counter().count()).isEqualTo(1);
        assertThat(metrics.get("pulsestream.persistence").tag("outcome", "failure").counter().count()).isEqualTo(1);
        assertThat(metrics.get("pulsestream.processing.duration").tag("outcome", "failed").timer().count()).isEqualTo(1);
    }

    @Test void serializationFailureRollsBackNormalOutcomeAndDlqFallbackIsValidJson() {
        var brokenMapper = mock(ObjectMapper.class);
        when(brokenMapper.writeValueAsString(any())).thenThrow(new IllegalStateException("serializer failed"));
        var broken = service(outbox, brokenMapper);
        assertThatThrownBy(() -> broken.consume(record(0, "serialization", "20"))).hasMessage("serializer failed");
        assertThat(count("processed_telemetry")).isZero();
        assertThat(count("anomaly_decisions")).isZero();
        var invalid = new TelemetryEvent("fallback", "tenant", "telemetry.reading", Instant.now(), "test", "1.0", null);
        broken.consume(record(0, invalid, new RecordHeaders()));
        assertThat(mapper.readValue(jdbc.queryForObject("SELECT payload FROM platform.delivery_outbox", String.class), DeadLetterEvent.class).event())
                .isEqualTo(invalid);
    }

    @Test void timeoutAndRetryAreVisibleAndDoNotAllowLaterOffsetsToOvertake() {
        delivery.consume(record(0, "timeout", "20"));
        delivery.consume(record(1, "later", "21"));
        properties.getProducer().setPublishTimeout(Duration.ofMillis(10));
        var blocked = sender(new CompletableFuture<>());
        var dispatcher = dispatcher(blocked);
        dispatcher.dispatch();
        dispatcher.dispatch(); // Backoff has not expired.
        verify(blocked, times(1)).send(anyString(), anyString(), anyString());
        assertThat(pending()).isEqualTo(2);
        assertThat(metrics.get("pulsestream.delivery.failed.pending").gauge().value()).isEqualTo(1);
        assertThat(metrics.get("pulsestream.delivery.pending").gauge().value()).isEqualTo(2);
        assertThat(metrics.get("pulsestream.delivery.oldest.pending.seconds").gauge().value()).isGreaterThanOrEqualTo(0);
        due();
        properties.getProducer().setPublishTimeout(Duration.ofSeconds(5));
        dispatcher(kafka).dispatch();
        assertThat(pending()).isZero();
        assertThat(metrics.get("pulsestream.delivery.retries").counter().count()).isEqualTo(1);
        assertThat(metrics.get("pulsestream.delivery.recovered").counter().count()).isEqualTo(1);
        assertThat(metrics.get("pulsestream.delivery.failures").counter().count()).isEqualTo(1);
        assertThat(publications("processed", "failure")).isEqualTo(1);
        assertThat(publications("processed", "retry")).isEqualTo(1);
        assertThat(publications("processed", "success")).isEqualTo(2);
    }

    private double publications(String destination, String outcome) {
        return metrics.get("pulsestream.publications").tags("destination", destination, "outcome", outcome).counter().count();
    }

    @Test void crashAfterBrokerAckBeforeDatabaseMarkerCausesDocumentedDuplicateAndRecovers() {
        delivery.consume(record(0, "ambiguous", "20"));
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION platform.reject_marker() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'simulated crash before marker'; END $$
                """);
        jdbc.execute("CREATE TRIGGER fail_marker BEFORE UPDATE ON platform.delivery_outbox FOR EACH ROW EXECUTE FUNCTION platform.reject_marker()");
        assertThatThrownBy(() -> dispatcher(kafka).dispatch()).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(pending()).isEqualTo(1);
        assertThat(publications("processed", "success")).isZero();
        jdbc.execute("DROP TRIGGER fail_marker ON platform.delivery_outbox");
        dispatcher(kafka).dispatch();
        assertThat(pending()).isZero();
        var values = read("telemetry.events.processed", "ambiguous", 2);
        assertThat(values).hasSize(2);
        assertThat(values.getFirst()).isEqualTo(values.getLast());
        assertThat(count("processed_telemetry")).isEqualTo(1);
    }

    @Test void crashBeforeSendAndConcurrentReplicaDispatchReleaseLocksWithoutLosingWork() throws Exception {
        delivery.consume(record(0, "concurrent", "20"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blocked = sender(new CompletableFuture<>());
        when(blocked.send(anyString(), anyString(), anyString())).thenAnswer(call -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            throw new AssertionError("process terminated before send");
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> dispatcher(blocked).dispatch());
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            dispatcher(kafka).dispatch(); // Another replica cannot own the same partition.
            assertThat(pending()).isEqualTo(1);
            release.countDown();
            assertThatThrownBy(() -> first.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(AssertionError.class);
        }
        dispatcher(kafka).dispatch();
        assertThat(pending()).isZero();
        assertThat(read("telemetry.events.processed", "concurrent", 1)).hasSize(1);
    }

    @Test void duplicatesReplayTenantProtectionAndFingerprintGuard() {
        var first = record(0, "duplicate", "20");
        delivery.consume(first);
        delivery.consume(first);
        delivery.consume(record(1, "duplicate", "22"));
        assertThat(count("processed_telemetry")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT value FROM platform.processed_telemetry", BigDecimal.class)).isEqualByComparingTo("20");
        var headers = new RecordHeaders().add(ReplayHeaders.REPLAY, "true".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        delivery.consume(record(2, record(2, "duplicate", "24").value(), headers));
        assertThat(jdbc.queryForObject("SELECT value FROM platform.processed_telemetry", BigDecimal.class)).isEqualByComparingTo("24");
        assertThat(count("delivery_outbox")).isEqualTo(2);
        assertThatThrownBy(() -> delivery.consume(record(0, "duplicate", "99"))).hasMessageContaining("coordinate changed");
        var event = first.value();
        var foreign = new TelemetryEvent(event.eventId(), "other-tenant", event.eventType(), event.timestamp(), event.source(), event.version(), event.payload());
        assertThatThrownBy(() -> delivery.consume(record(3, foreign, headers)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(count("processing_receipts")).isEqualTo(3);
    }

    @Test void listenerOffsetsRemainUncommittedOnFailureAndRecoverCommittedOutcomeAfterCrash() throws Exception {
        broker.addTopics(raw);
        var event = record(0, "offset", "20").value();
        kafka.send(raw, TelemetryOrderingKey.of(event.tenantId(), event.payload().deviceId()), mapper.writeValueAsString(event))
                .get(10, TimeUnit.SECONDS);
        properties.getConsumer().setGroupId(raw);
        var config = new KafkaConsumerConfiguration();
        var factory = config.telemetryKafkaListenerContainerFactory(config.telemetryConsumerFactory(properties), properties);
        doThrow(new DataAccessResourceFailureException("db down")).when(outbox).enqueue(anyLong(), anyString(), any(), anyString());
        var failed = factory.createContainer(raw);
        failed.getContainerProperties().setMessageListener((MessageListener<String, TelemetryEvent>) delivery::consume);
        failed.start();
        try {
            await(() -> !failed.isRunning());
            assertThat(committed()).isEqualTo(0);
            assertThat(count("processing_receipts")).isZero();
        } finally { failed.stop(); }
        var restarted = service(new DeliveryOutbox(jdbc), mapper);
        var crash = factory.createContainer(raw);
        crash.getContainerProperties().setMessageListener((MessageListener<String, TelemetryEvent>) record -> {
            restarted.consume(record);
            throw new IllegalStateException("process crash after database commit");
        });
        crash.start();
        try {
            await(() -> !crash.isRunning());
            assertThat(committed()).isZero();
            assertThat(count("processing_receipts")).isEqualTo(1);
            assertThat(pending()).isEqualTo(1);
        } finally { crash.stop(); }
        var recovered = factory.createContainer(raw);
        recovered.getContainerProperties().setMessageListener((MessageListener<String, TelemetryEvent>) new TelemetryEventConsumer(restarted)::consumeTelemetryRecord);
        recovered.start();
        try {
            await(() -> committed() == 1);
            assertThat(count("processing_receipts")).isEqualTo(1);
            assertThat(count("processed_telemetry")).isEqualTo(1);
        } finally { recovered.stop(); }
        dispatcher(kafka).dispatch();
        assertThat(pending()).isZero();
    }

    private long committed() {
        try (var admin = Admin.create(Map.of("bootstrap.servers", broker.getBrokersAsString()))) {
            var offsets = admin.listConsumerGroupOffsets(raw).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
            var offset = offsets.get(new TopicPartition(raw, 0));
            return offset == null ? 0 : offset.offset();
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    private KafkaTemplate<String, String> sender(CompletableFuture<org.springframework.kafka.support.SendResult<String, String>> result) {
        @SuppressWarnings("unchecked") KafkaTemplate<String, String> sender = mock(KafkaTemplate.class);
        when(sender.send(anyString(), anyString(), anyString())).thenReturn(result);
        return sender;
    }

    private ConsumerRecord<String, TelemetryEvent> record(long offset, String id, String value) {
        return record(offset, new TelemetryEvent(id, "tenant", "telemetry.reading", Instant.parse("2026-01-01T00:00:00Z"), "test", "1.0",
                new TelemetryPayload("device", "sensor", "temperature", new BigDecimal(value), "c", "room")), new RecordHeaders());
    }

    private ConsumerRecord<String, TelemetryEvent> record(long offset, TelemetryEvent event, org.apache.kafka.common.header.Headers headers) {
        return new ConsumerRecord<>(raw, 0, offset, 1000 + offset, TimestampType.CREATE_TIME, 0, 0,
                TelemetryOrderingKey.of(event.tenantId(), "device"), event, headers, Optional.empty());
    }

    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM platform." + table, Integer.class); }
    private int pending() { return jdbc.queryForObject("SELECT count(*) FROM platform.delivery_outbox WHERE delivered_at IS NULL", Integer.class); }
    private void due() { jdbc.update("UPDATE platform.delivery_outbox SET next_attempt_at = now() - interval '1 second'"); }

    private List<String> read(String topic, String key, int expected) {
        var values = new ArrayList<String>();
        try (var consumer = new KafkaConsumer<String, String>(Map.of("bootstrap.servers", broker.getBrokersAsString(),
                "group.id", UUID.randomUUID().toString(), "auto.offset.reset", "earliest", "enable.auto.commit", false),
                new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of(topic));
            long end = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (values.size() < expected && System.nanoTime() < end) {
                for (var record : consumer.poll(Duration.ofMillis(100))) if (key.equals(record.key())) values.add(record.value());
            }
        }
        assertThat(values).hasSize(expected);
        return values;
    }

    private void await(BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(100);
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
