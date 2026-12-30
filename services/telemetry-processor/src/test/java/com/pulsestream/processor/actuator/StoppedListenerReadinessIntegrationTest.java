package com.pulsestream.processor.actuator;

import com.pulsestream.processor.consumer.TelemetryEventConsumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A stopped raw listener fails the kubelet readiness path and leaves the liveness path alone. */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
class StoppedListenerReadinessIntegrationTest {

    @Value("${local.server.port}")
    private int serverPort;

    @Autowired
    private TestRestTemplate restTemplate;

    @MockitoBean
    private KafkaListenerEndpointRegistry registry;

    @Test
    void stoppedRawListenerFailsReadinessButNotLiveness() {
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        when(registry.getListenerContainer(TelemetryEventConsumer.LISTENER_ID)).thenReturn(container);

        assertThat(statusOf("/readyz")).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(statusOf("/livez")).isEqualTo(HttpStatus.OK);

        when(container.isRunning()).thenReturn(true);
        when(container.isInExpectedState()).thenReturn(true);

        assertThat(statusOf("/readyz")).isEqualTo(HttpStatus.OK);
    }

    private Object statusOf(String path) {
        return restTemplate.getForEntity("http://localhost:" + serverPort + path, String.class).getStatusCode();
    }
}
