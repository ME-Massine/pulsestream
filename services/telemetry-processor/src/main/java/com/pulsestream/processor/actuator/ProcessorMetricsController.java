package com.pulsestream.processor.actuator;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProcessorMetricsController {
    private static final MediaType PROMETHEUS_TEXT = MediaType.parseMediaType("text/plain;version=0.0.4;charset=utf-8");

    private final ObjectProvider<PrometheusMeterRegistry> registries;

    public ProcessorMetricsController(ObjectProvider<PrometheusMeterRegistry> registries) {
        this.registries = registries;
    }

    @GetMapping("/metrics")
    public ResponseEntity<String> metrics() {
        PrometheusMeterRegistry registry = registries.getIfAvailable();
        if (registry == null) {
            return ResponseEntity.status(503).build();
        }
        return ResponseEntity.ok().contentType(PROMETHEUS_TEXT).body(registry.scrape());
    }
}
