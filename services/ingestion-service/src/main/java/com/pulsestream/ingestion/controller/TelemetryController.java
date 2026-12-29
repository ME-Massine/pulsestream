package com.pulsestream.ingestion.controller;

import com.pulsestream.ingestion.dto.TelemetryIngestionRequestDto;
import com.pulsestream.ingestion.mapper.TelemetryEventMapper;
import com.pulsestream.ingestion.model.TelemetryEvent;
import com.pulsestream.ingestion.service.KafkaProducerService;
import com.pulsestream.ingestion.security.IngestionSecurity;
import com.pulsestream.ingestion.security.ProducerIdentity;
import java.util.Optional;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(TelemetryController.PATH)
public class TelemetryController {

    public static final String PATH = "/api/v1/events";

    private final TelemetryEventMapper telemetryEventMapper;
    private final KafkaProducerService kafkaProducerService;
    private final Tracer tracer;
    private final Optional<IngestionSecurity> security;

    public TelemetryController(
            TelemetryEventMapper telemetryEventMapper,
            KafkaProducerService kafkaProducerService,
            OpenTelemetry openTelemetry,
            Optional<IngestionSecurity> security
    ) {
        this.telemetryEventMapper = telemetryEventMapper;
        this.kafkaProducerService = kafkaProducerService;
        this.security = security;
        this.tracer = openTelemetry.getTracer(TelemetryController.class.getName());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void ingestTelemetry(@Valid @RequestBody TelemetryIngestionRequestDto request,
            @RequestAttribute(name = ProducerIdentity.REQUEST_ATTRIBUTE, required = false) ProducerIdentity identity) {
        security.ifPresent(boundary -> boundary.authorize(identity, request));
        Span span = tracer.spanBuilder("TelemetryController.ingestTelemetry").startSpan();
        span.setAttribute("pulsestream.event.id", request.eventId());
        span.setAttribute("pulsestream.tenant.id", request.tenantId());
        span.setAttribute("pulsestream.event.type", request.eventType());
        span.setAttribute("pulsestream.event.source", request.source());

        try (Scope scope = span.makeCurrent()) {
            TelemetryEvent telemetryEvent = telemetryEventMapper.toModel(request);
            kafkaProducerService.publishTelemetryEvent(telemetryEvent);
        } catch (RuntimeException ex) {
            span.recordException(ex);
            span.setStatus(StatusCode.ERROR, ex.getMessage());
            throw ex;
        } finally {
            span.end();
        }
    }
}