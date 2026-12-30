package com.pulsestream.processor.actuator;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.pulsestream.processor.consumer.TelemetryEventConsumer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.event.EventListener;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.event.ConsumerRetryAuthEvent;
import org.springframework.kafka.event.ConsumerRetryAuthSuccessfulEvent;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.stereotype.Component;

/**
 * Reports whether the raw telemetry listener can consume. It is part of the readiness group, so a
 * pod is not Ready while its listener is stopped or is retrying a Kafka authentication or
 * authorization error. An unreachable broker does not affect it. The DLQ replay listener is
 * excluded because it is normally stopped.
 */
@Component
public class TelemetryListenerHealthIndicator implements HealthIndicator {

    private final ObjectProvider<KafkaListenerEndpointRegistry> registries;

    // Consumers currently failing authentication; each concurrent child reports its own events.
    private final Set<MessageListenerContainer> failingConsumers = ConcurrentHashMap.newKeySet();

    public TelemetryListenerHealthIndicator(ObjectProvider<KafkaListenerEndpointRegistry> registries) {
        this.registries = registries;
    }

    @EventListener
    public void onAuthRetry(ConsumerRetryAuthEvent event) {
        if (isRawListener(event.getContainer(MessageListenerContainer.class))) {
            failingConsumers.add(event.getSource(MessageListenerContainer.class));
        }
    }

    @EventListener
    public void onAuthRecovered(ConsumerRetryAuthSuccessfulEvent event) {
        failingConsumers.remove(event.getSource(MessageListenerContainer.class));
    }

    @Override
    public Health health() {
        KafkaListenerEndpointRegistry registry = registries.getIfAvailable();
        MessageListenerContainer container = registry == null
                ? null
                : registry.getListenerContainer(TelemetryEventConsumer.LISTENER_ID);
        if (container == null) {
            return Health.unknown().withDetail("listener", "not registered").build();
        }
        if (!container.isRunning() || !container.isInExpectedState()) {
            return Health.down().withDetail("listener", "stopped").build();
        }
        failingConsumers.removeIf(consumer -> !consumer.isRunning());
        if (!failingConsumers.isEmpty()) {
            return Health.down().withDetail("listener", "retrying Kafka authentication").build();
        }
        return Health.up().build();
    }

    private static boolean isRawListener(MessageListenerContainer container) {
        return container != null && TelemetryEventConsumer.LISTENER_ID.equals(container.getListenerId());
    }
}
