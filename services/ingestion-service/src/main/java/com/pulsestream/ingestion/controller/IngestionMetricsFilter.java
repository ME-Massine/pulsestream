package com.pulsestream.ingestion.controller;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

// Runs outside the security filter, whose default order is LOWEST_PRECEDENCE, so requests it rejects are counted.
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 1)
public class IngestionMetricsFilter extends OncePerRequestFilter {
    private final Counter accepted;
    private final Counter rejected;
    private final Counter failed;

    public IngestionMetricsFilter(MeterRegistry registry) {
        accepted = requests(registry, "accepted");
        rejected = requests(registry, "rejected");
        failed = requests(registry, "failed");
    }

    private static Counter requests(MeterRegistry registry, String outcome) {
        return Counter.builder("pulsestream.ingestion.requests")
                .description("Telemetry ingestion requests by final outcome")
                .tag("outcome", outcome)
                .register(registry);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod())
                || !(request.getContextPath() + TelemetryController.PATH).equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Counter result = failed;
        try {
            chain.doFilter(request, response);
            int status = response.getStatus();
            if (status == HttpServletResponse.SC_ACCEPTED) {
                result = accepted;
            } else if (status >= 400 && status < 500) {
                result = rejected;
            }
        } finally {
            result.increment();
        }
    }
}
