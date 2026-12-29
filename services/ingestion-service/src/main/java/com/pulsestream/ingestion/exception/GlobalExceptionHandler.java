package com.pulsestream.ingestion.exception;

import com.pulsestream.ingestion.security.IngestionRejection;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Global exception handler for standardized error reporting across the service.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * Handles validation errors from JSR-303 annotations.
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationException(
            MethodArgumentNotValidException ex, HttpServletRequest request) {

        List<ErrorResponse.ValidationError> validationErrors = ex.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(error -> new ErrorResponse.ValidationError(
                        error.getField(),
                        error.getDefaultMessage()))
                .collect(Collectors.toList());

        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.BAD_REQUEST.value(),
                "Bad Request",
                "Validation failed",
                request.getRequestURI(),
                validationErrors
        );

        log.warn("Validation failure at {}", request.getRequestURI());
        return ResponseEntity.badRequest().body(response);
    }

    /**
     * Handles cases where the JSON payload is malformed or missing.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleMessageNotReadable(
            HttpMessageNotReadableException ex, HttpServletRequest request) {

        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.BAD_REQUEST.value(),
                "Bad Request",
                "Malformed JSON request body or missing required payload.",
                request.getRequestURI(),
                List.of()
        );

        log.warn("Malformed telemetry JSON received");
        return ResponseEntity.badRequest().body(response);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleUnsupportedMediaType(HttpServletRequest request) {
        var status = HttpStatus.UNSUPPORTED_MEDIA_TYPE;
        return ResponseEntity.status(status).body(new ErrorResponse(Instant.now(), status.value(),
                status.getReasonPhrase(), "A JSON request body is required.", request.getRequestURI(), List.of()));
    }

    @ExceptionHandler(IngestionRejection.class)
    public ResponseEntity<ErrorResponse> handleIngestionRejection(IngestionRejection ex, HttpServletRequest request) {
        return ingestionRejectionResponse(ex, request);
    }

    public static ResponseEntity<ErrorResponse> ingestionRejectionResponse(
            IngestionRejection ex, HttpServletRequest request) {
        HttpStatus status = ex.status();
        var response = ResponseEntity.status(status).cacheControl(CacheControl.noStore());
        if (status == HttpStatus.TOO_MANY_REQUESTS) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(ex.retryAfterSeconds()));
        } else if (status == HttpStatus.UNAUTHORIZED) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        if (!acceptsJson(request)) {
            return response.build();
        }
        return response.contentType(MediaType.APPLICATION_JSON)
                .body(new ErrorResponse(Instant.now(), status.value(), status.getReasonPhrase(),
                        status.getReasonPhrase(), request.getRequestURI(), List.of()));
    }

    private static boolean acceptsJson(HttpServletRequest request) {
        try {
            var accepted = MediaType.parseMediaTypes(Collections.list(request.getHeaders(HttpHeaders.ACCEPT)));
            if (accepted.isEmpty()) {
                return true;
            }

            // A specific exclusion overrides any broader wildcard that accepts JSON.
            return accepted.stream()
                    .filter(range -> range.includes(MediaType.APPLICATION_JSON))
                    .min(Comparator.comparing(MediaType::isWildcardType)
                            .thenComparing(MediaType::isWildcardSubtype)
                            .thenComparing(Comparator.comparingDouble(MediaType::getQualityValue).reversed()))
                    .map(range -> range.getQualityValue() > 0)
                    .orElse(false);
        } catch (InvalidMediaTypeException ex) {
            return false;
        }
    }

    /**
     * Handles Kafka publishing failures after request validation has succeeded.
     */
    @ExceptionHandler(TelemetryPublishingException.class)
    public ResponseEntity<ErrorResponse> handleTelemetryPublishingException(
            TelemetryPublishingException ex, HttpServletRequest request) {

        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.SERVICE_UNAVAILABLE.value(),
                "Service Unavailable",
                "Telemetry event could not be accepted because publishing is currently unavailable.",
                request.getRequestURI(),
                List.of()
        );

        log.warn("Kafka publishing failure while processing request to {}", request.getRequestURI(), ex);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(response);
    }

    /**
     * Catch-all handler for any other unhandled exceptions.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGenericException(
            Exception ex, HttpServletRequest request) {

        log.error("Unhandled exception occurred while processing request to {}", request.getRequestURI(), ex);

        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.INTERNAL_SERVER_ERROR.value(),
                "Internal Server Error",
                "An unexpected error occurred. Please contact system administrator.",
                request.getRequestURI(),
                List.of()
        );

        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }
}
