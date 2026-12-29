package com.pulsestream.ingestion.security;

import com.pulsestream.ingestion.service.KafkaProducerService;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pulsestream.ingestion.security.enabled=true",
        "spring.data.redis.ssl.enabled=true",
        "spring.data.redis.username=producer",
        "spring.data.redis.password=test-password",
        "otel.instrumentation.spring-webmvc.enabled=false",
        "otel.traces.exporter=none"
})
class SecureIngestionHttpTest {

    private static final String FIRST = token(1);
    private static final String ROTATED = token(2);
    private static final String BODY = """
            {"eventId":"event-secure","tenantId":"factory-01","source":"gateway",
             "eventType":"telemetry.reading","timestamp":"2026-11-01T12:00:00Z","version":"1.0",
             "payload":{"deviceId":"sensor-1","deviceType":"temperature_sensor","metric":"temperature",
                        "value":21.4,"unit":"C","location":"room"}}
            """;
    private static Path registry;

    @LocalServerPort
    int port;

    @MockitoBean
    KafkaProducerService publisher;

    @MockitoBean
    StringRedisTemplate redis;

    @Autowired
    MeterRegistry metrics;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @DynamicPropertySource
    static void configureRegistry(DynamicPropertyRegistry properties) throws Exception {
        registry = Files.createTempFile("ingestion-producers-", ".json");
        Files.writeString(registry, """
                {"credentials":[
                  {"sha256":"%s","tenantId":"factory-01","source":"gateway"},
                  {"sha256":"%s","tenantId":"factory-01","source":"gateway"}]}
                """.formatted(digest(FIRST), digest(ROTATED)));
        properties.add("pulsestream.ingestion.security.credentials-file", registry::toString);
    }

    @AfterAll
    static void removeRegistry() throws Exception {
        if (registry != null) {
            Files.deleteIfExists(registry);
        }
    }

    @BeforeEach
    void allowQuotaByDefault() {
        when(redis.execute(any(RedisScript.class), anyList(), eq("60"), eq("60000"))).thenReturn(0L);
    }

    @Test
    void rejectsInvalidCredentialsBeforeParsingAndAuditsWithoutSecrets(CapturedOutput output) throws Exception {
        assertThat(post("not JSON", null).statusCode()).isEqualTo(401);
        var response = post(BODY, token(3));
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        assertThat(send(request().header("Authorization", "Basic " + FIRST)
                .POST(HttpRequest.BodyPublishers.ofString(BODY))).statusCode()).isEqualTo(401);
        assertThat(send(request().header("Authorization", "Bearer " + FIRST)
                .header("Authorization", "Bearer " + ROTATED)
                .POST(HttpRequest.BodyPublishers.ofString(BODY))).statusCode()).isEqualTo(401);
        assertThat(metrics.get("pulsestream.ingestion.rejections").tag("reason", "invalid_credentials")
                .counter().count()).isGreaterThanOrEqualTo(4);
        assertThat(output.getAll()).contains("reason=invalid_credentials status=401").doesNotContain(FIRST, ROTATED);
        verifyNoInteractions(redis, publisher);
    }

    @Test
    void rejectsTenantAndSourceMismatchWithoutPublishing(CapturedOutput output) throws Exception {
        assertThat(post(BODY.replace("factory-01", "factory-02"), FIRST).statusCode()).isEqualTo(403);
        assertThat(post(BODY.replace("gateway", "Gateway"), FIRST).statusCode()).isEqualTo(403);
        // The credential's producer is logged, not the tenant that the request claimed.
        assertThat(output.getAll())
                .contains("reason=unauthorized_producer status=403 tenant=factory-01 source=gateway")
                .doesNotContain("tenant=factory-02");
        verify(redis, times(2)).execute(any(RedisScript.class), anyList(), eq("60"), eq("60000"));
        verifyNoInteractions(publisher);
    }

    @Test
    void rejectsMalformedAndOversizeBodiesWithoutLoggingTheirContents(CapturedOutput output) throws Exception {
        assertThat(post("{" + FIRST, FIRST).statusCode()).isEqualTo(400);
        assertThat(post(BODY.replace("sensor-1", ""), FIRST).statusCode()).isEqualTo(400);
        assertThat(post(BODY + "{}", FIRST).statusCode()).isEqualTo(400);
        assertThat(post("x".repeat(65537), FIRST).statusCode()).isEqualTo(413);
        var oversized = new byte[65537];
        assertThat(send(request().header("Authorization", "Bearer " + FIRST)
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(oversized)))
                .build()).statusCode()).isEqualTo(413);
        assertThat(send(request().header("Authorization", "Bearer " + FIRST).header("Content-Encoding", "gzip")
                .POST(HttpRequest.BodyPublishers.ofString(BODY))).statusCode()).isEqualTo(415);
        assertThat(output.getAll()).contains("reason=malformed_request", "reason=body_too_large", "reason=unsupported_encoding")
                .doesNotContain(FIRST, ROTATED);
        verify(redis, times(6)).execute(any(RedisScript.class), anyList(), eq("60"), eq("60000"));
        verifyNoInteractions(publisher);
    }

    @Test
    void malformedRequestConsumesQuotaBeforeParsingAcrossRotatedTokens() throws Exception {
        var keys = new java.util.ArrayList<List<String>>();
        when(redis.execute(any(RedisScript.class), anyList(), eq("60"), eq("60000"))).thenAnswer(call -> {
            keys.add(call.getArgument(1));
            return keys.size() == 1 ? 0L : 1401L;
        });

        assertThat(post("not JSON", FIRST).statusCode()).isEqualTo(400);
        var limited = post("not JSON", ROTATED);
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(limited.headers().firstValue("Retry-After")).contains("2");
        assertThat(keys).hasSize(2);
        assertThat(keys.getFirst()).isEqualTo(keys.getLast());
        verifyNoInteractions(publisher);
    }

    @Test
    void acceptsValidTelemetryAndSharesQuotaAcrossRotatedCredentials() throws Exception {
        var keys = new java.util.ArrayList<List<String>>();
        when(redis.execute(any(RedisScript.class), anyList(), eq("60"), eq("60000"))).thenAnswer(call -> {
            keys.add(call.getArgument(1));
            return keys.size() == 1 ? 0L : 1401L;
        });

        assertThat(post(BODY + " ".repeat(65536 - BODY.length()), FIRST).statusCode()).isEqualTo(202);
        var limited = post(BODY, ROTATED);
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(limited.headers().firstValue("Retry-After")).contains("2");
        assertThat(keys).hasSize(2);
        assertThat(keys.getFirst()).isEqualTo(keys.getLast());
        verify(publisher).publishTelemetryEvent(argThat(event -> event.eventId().equals("event-secure")));
        verifyNoMoreInteractions(publisher);
    }

    @Test
    void failsClosedWhenRedisIsDownOrReturnsNoDecision() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), eq("60"), eq("60000")))
                .thenThrow(new DataAccessResourceFailureException("confidential-backend-details"))
                .thenReturn(null, -1L);
        for (int attempt = 0; attempt < 3; attempt++) {
            var response = post(BODY, FIRST);
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.body()).doesNotContain("confidential-backend-details");
        }
        verifyNoInteractions(publisher);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "application/json;q=0, */*;q=1"})
    void preservesRejectionStatusesAndHeadersWhenJsonIsUnacceptable(String accept) throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), eq("60"), eq("60000")))
                .thenReturn(0L, 1401L)
                .thenThrow(new DataAccessResourceFailureException("quota unavailable"));

        assertBodylessRejection(postWithAccept(BODY.replace("factory-01", "factory-02"), accept), 403);
        var limited = postWithAccept(BODY, accept);
        assertBodylessRejection(limited, 429);
        assertThat(limited.headers().firstValue("Retry-After")).contains("2");
        assertBodylessRejection(postWithAccept(BODY, accept), 503);
        verifyNoInteractions(publisher);
    }

    @Test
    void returnsJsonWhenAnAcceptableMediaRangeIncludesJson() throws Exception {
        var response = postWithAccept(BODY.replace("factory-01", "factory-02"),
                "text/plain, application/*;q=0.5");
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(response.body()).contains("\"status\":403");
        verifyNoInteractions(publisher);
    }

    @Test
    void countsBoundaryRejectionsInRequestMetrics() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), eq("60"), eq("60000")))
                .thenReturn(1401L)
                .thenThrow(new DataAccessResourceFailureException("quota unavailable"));
        double rejected = requests("rejected");
        double failed = requests("failed");
        double unauthorized = httpRequests("401");
        double limited = httpRequests("429");
        double unavailable = httpRequests("503");

        assertThat(post(BODY, null).statusCode()).isEqualTo(401);
        assertThat(post(BODY, FIRST).statusCode()).isEqualTo(429);
        assertThat(post(BODY, FIRST).statusCode()).isEqualTo(503);

        // The response can reach the client before the server-side filters finish recording it.
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(requests("rejected") - rejected).isEqualTo(2);
            assertThat(requests("failed") - failed).isEqualTo(1);
            assertThat(httpRequests("401") - unauthorized).isEqualTo(1);
            assertThat(httpRequests("429") - limited).isEqualTo(1);
            assertThat(httpRequests("503") - unavailable).isEqualTo(1);
        });
        verifyNoInteractions(publisher);
    }

    private double requests(String outcome) {
        return metrics.get("pulsestream.ingestion.requests").tag("outcome", outcome).counter().count();
    }

    private double httpRequests(String status) {
        return metrics.find("http.server.requests").tag("uri", "/api/v1/events").tag("status", status)
                .timers().stream().mapToLong(timer -> timer.count()).sum();
    }

    private HttpResponse<String> postWithAccept(String body, String accept) throws Exception {
        return send(request().header("Accept", accept).header("Authorization", "Bearer " + FIRST)
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private void assertBodylessRejection(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(response.body()).isEmpty();
    }

    private HttpResponse<String> post(String body, String token) throws Exception {
        var request = request();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return send(request.POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return send(request.build());
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/events"))
                .header("Content-Type", "application/json");
    }

    private static String token(int marker) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) marker;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String digest(String token) {
        return HexFormat.of().formatHex(ProducerCredentials.sha256(token));
    }
}
