package com.pulsestream.ingestion.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class IngestionSecurityConfigurationTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(IngestionSecurityConfiguration.class);

    @Test
    void missingSettingKeepsSecurityOnAndRefusesToStartWithoutItsDependencies() {
        context.run(result -> assertThat(result).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "", "flase", "off", "0"})
    void onlyFalseDisablesSecurity(String value) {
        context.withPropertyValues("pulsestream.ingestion.security.enabled=" + value)
                .run(result -> assertThat(result).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "FALSE"})
    void explicitOptOutDisablesSecurity(String value) {
        context.withPropertyValues("pulsestream.ingestion.security.enabled=" + value)
                .run(result -> assertThat(result).hasNotFailed()
                        .doesNotHaveBean(IngestionSecurity.class)
                        .doesNotHaveBean("ingestionSecurityFilter"));
    }
}
