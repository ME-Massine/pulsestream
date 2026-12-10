package com.pulsestream.ingestion.security;

import com.pulsestream.ingestion.exception.ErrorResponse;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import static com.pulsestream.ingestion.security.IngestionRejection.Reason.*;

final class IngestionSecurityFilter extends OncePerRequestFilter {

    static final int MAX_BODY_BYTES = 64 * 1024;

    private static final TextMapGetter<HttpServletRequest> TRACE_HEADERS = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(HttpServletRequest request) {
            return List.of("traceparent", "tracestate");
        }

        @Override
        public String get(HttpServletRequest request, String key) {
            return request.getHeader(key);
        }
    };

    private final ProducerCredentials credentials;
    private final IngestionSecurityAudit audit;
    private final JsonMapper json;
    private final Tracer tracer;

    IngestionSecurityFilter(ProducerCredentials credentials, IngestionSecurityAudit audit, JsonMapper json,
            OpenTelemetry telemetry) {
        this.credentials = credentials;
        this.audit = audit;
        this.json = json;
        this.tracer = telemetry.getTracer(IngestionSecurityFilter.class.getName());
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // The service has one POST API. Cover every servlet path spelling that might map to it.
        return !"POST".equals(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var parent = W3CTraceContextPropagator.getInstance().extract(Context.root(), request, TRACE_HEADERS);
        var span = tracer.spanBuilder("POST ingestion").setSpanKind(SpanKind.SERVER).setParent(parent).startSpan();
        try (var scope = span.makeCurrent()) {
            handleRequest(request, response, chain);
            span.setAttribute("http.response.status_code", response.getStatus());
        } finally {
            span.end();
        }
    }

    private void handleRequest(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
        ProducerIdentity identity = headers.hasMoreElements() ? credentials.authenticate(headers.nextElement()) : null;
        if (identity == null || headers.hasMoreElements()) {
            reject(response, INVALID_CREDENTIALS);
            return;
        }

        var encodings = request.getHeaders(HttpHeaders.CONTENT_ENCODING);
        if (encodings.hasMoreElements()
                && (!"identity".equalsIgnoreCase(encodings.nextElement()) || encodings.hasMoreElements())) {
            reject(response, UNSUPPORTED_ENCODING);
            return;
        }

        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            reject(response, BODY_TOO_LARGE);
            return;
        }
        byte[] body;
        try {
            body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        } catch (IOException ex) {
            reject(response, MALFORMED_REQUEST);
            return;
        }
        if (body.length > MAX_BODY_BYTES) {
            reject(response, BODY_TOO_LARGE);
            return;
        }

        request.setAttribute(ProducerIdentity.REQUEST_ATTRIBUTE, identity);
        chain.doFilter(new BufferedRequest(request, body), response);
        if (response.getStatus() == HttpStatus.BAD_REQUEST.value()) {
            audit.rejection(MALFORMED_REQUEST);
        } else if (response.getStatus() == HttpStatus.UNSUPPORTED_MEDIA_TYPE.value()) {
            audit.rejection(UNSUPPORTED_MEDIA_TYPE);
        }
    }

    private void reject(HttpServletResponse response, IngestionRejection.Reason reason) throws IOException {
        var rejection = audit.rejection(reason);
        var status = rejection.status();
        response.setStatus(status.value());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (status == HttpStatus.UNAUTHORIZED) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), new ErrorResponse(Instant.now(), status.value(),
                status.getReasonPhrase(), status.getReasonPhrase(), "/api/v1/events", List.of()));
    }

    private static final class BufferedRequest extends HttpServletRequestWrapper {

        private final ByteArrayInputStream body;

        BufferedRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = new ByteArrayInputStream(body);
        }

        @Override
        public ServletInputStream getInputStream() {
            return new ServletInputStream() {
                @Override
                public int read() {
                    return body.read();
                }

                @Override
                public int read(byte[] bytes, int offset, int length) {
                    return body.read(bytes, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return body.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new IllegalStateException("Telemetry JSON is read synchronously");
                }
            };
        }
    }
}
