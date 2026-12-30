package com.pulsestream.processor.actuator;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.pulsestream.processor.config.KafkaConsumerConfiguration;
import com.pulsestream.processor.config.TelemetryProcessorKafkaProperties;
import com.pulsestream.processor.consumer.DeadLetterEventConsumer;
import com.pulsestream.processor.consumer.TelemetryEventConsumer;
import com.pulsestream.processor.model.TelemetryEvent;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.GroupAuthorizationException;
import org.apache.kafka.common.errors.SaslAuthenticationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Status;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.event.ConsumerRetryAuthEvent;
import org.springframework.kafka.event.ConsumerRetryAuthSuccessfulEvent;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.listener.MessageListenerContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TelemetryListenerHealthIndicatorTest {

    private final AtomicReference<RuntimeException> pollFailure = new AtomicReference<>();

    private final KafkaListenerEndpointRegistry registry = mock(KafkaListenerEndpointRegistry.class);

    private final TelemetryListenerHealthIndicator indicator = new TelemetryListenerHealthIndicator(provide(registry));

    private ConcurrentMessageListenerContainer<String, TelemetryEvent> container;

    @AfterEach
    void stopContainer() {
        if (container != null) {
            container.stop();
        }
    }

    @Test
    void recoversFromAuthenticationAndAuthorizationErrorsWithoutARestart() {
        startListener(Duration.ofMillis(50));
        awaitStatus(Status.UP);

        for (KafkaException failure : Set.of(
                new SaslAuthenticationException("invalid credentials"),
                new GroupAuthorizationException("telemetry-processor"))) {
            pollFailure.set(failure);
            awaitStatus(Status.DOWN);
            assertThat(container.isRunning()).isTrue();

            pollFailure.set(null);
            awaitStatus(Status.UP);
        }
    }

    @Test
    void reportsAListenerThatStoppedOnAFatalError() {
        startListener(null);
        awaitStatus(Status.UP);

        pollFailure.set(new SaslAuthenticationException("invalid credentials"));

        await(() -> !container.isRunning());
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(indicator.health().getDetails()).containsEntry("listener", "stopped");
    }

    @Test
    void ignoresAuthenticationErrorsOfTheReplayListener() {
        startListener(Duration.ofMillis(50));
        MessageListenerContainer replay = mock(MessageListenerContainer.class);
        when(replay.getListenerId()).thenReturn(DeadLetterEventConsumer.LISTENER_ID);
        when(replay.isRunning()).thenReturn(true);

        indicator.onAuthRetry(new ConsumerRetryAuthEvent(
                replay, replay, ConsumerRetryAuthEvent.Reason.AUTHENTICATION));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void isUnknownWithoutARegisteredListener() {
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(new TelemetryListenerHealthIndicator(provide(null)).health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @SuppressWarnings("unchecked")
    private void startListener(Duration retryInterval) {
        Consumer<String, TelemetryEvent> consumer = mock(Consumer.class);
        when(consumer.poll(any())).thenAnswer(invocation -> {
            Thread.sleep(10);
            RuntimeException failure = pollFailure.get();
            if (failure != null) {
                throw failure;
            }
            return ConsumerRecords.empty();
        });
        ConsumerFactory<String, TelemetryEvent> consumers = mock(ConsumerFactory.class);
        when(consumers.createConsumer(any(), any(), any(), any())).thenReturn(consumer);
        when(consumers.getConfigurationProperties()).thenReturn(Map.of());

        var properties = new TelemetryProcessorKafkaProperties();
        properties.getConsumer().setAuthExceptionRetryInterval(retryInterval);
        container = new KafkaConsumerConfiguration()
                .telemetryKafkaListenerContainerFactory(consumers, properties)
                .createContainer("telemetry.events.raw");
        container.setBeanName(TelemetryEventConsumer.LISTENER_ID);
        container.getContainerProperties().setGroupId("telemetry-processor");
        container.getContainerProperties().setMessageListener((MessageListener<String, TelemetryEvent>) record -> { });
        container.setApplicationEventPublisher(event -> {
            if (event instanceof ConsumerRetryAuthEvent retry) {
                indicator.onAuthRetry(retry);
            } else if (event instanceof ConsumerRetryAuthSuccessfulEvent recovered) {
                indicator.onAuthRecovered(recovered);
            }
        });
        when(registry.getListenerContainer(TelemetryEventConsumer.LISTENER_ID)).thenReturn(container);
        container.start();
    }

    private void awaitStatus(Status expected) {
        await(() -> expected.equals(indicator.health().getStatus()));
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within 10 seconds").isLessThan(deadline);
            try {
                Thread.sleep(10);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<KafkaListenerEndpointRegistry> provide(KafkaListenerEndpointRegistry registry) {
        ObjectProvider<KafkaListenerEndpointRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(registry);
        return provider;
    }
}
