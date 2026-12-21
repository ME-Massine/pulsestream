package com.pulsestream.ingestion.security;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "pulsestream.ingestion.security.enabled", havingValue = "true")
class IngestionSecurityConfiguration {

    @Bean
    IngestionSecurityAudit ingestionSecurityAudit(MeterRegistry registry) {
        return new IngestionSecurityAudit(registry);
    }

    @Bean
    IngestionSecurity ingestionSecurity(StringRedisTemplate redis, IngestionSecurityAudit audit,
            DataRedisProperties redisProperties,
            @Value("${pulsestream.ingestion.security.rate-limit:60}") int limit,
            @Value("${pulsestream.ingestion.security.rate-window-ms:60000}") long windowMillis) {
        if (!redisProperties.getSsl().isEnabled() || !StringUtils.hasText(redisProperties.getUsername())
                || !StringUtils.hasText(redisProperties.getPassword())) {
            throw new IllegalStateException("Ingestion security requires Redis TLS and authentication");
        }
        return new IngestionSecurity(new ProducerRateLimiter(redis, limit, windowMillis), audit);
    }

    @Bean
    FilterRegistrationBean<IngestionSecurityFilter> ingestionSecurityFilter(JsonMapper json,
            OpenTelemetry telemetry, IngestionSecurityAudit audit, IngestionSecurity security,
            @Value("${pulsestream.ingestion.security.credentials-file:/run/pulsestream/ingestion/credentials.json}")
            Path credentialsFile) {
        var filter = new IngestionSecurityFilter(ProducerCredentials.load(credentialsFile), security, audit, json, telemetry);
        return new FilterRegistrationBean<>(filter);
    }
}
