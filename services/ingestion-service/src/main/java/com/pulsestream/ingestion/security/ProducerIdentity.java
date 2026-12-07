package com.pulsestream.ingestion.security;

public record ProducerIdentity(String tenantId, String source) {

    public static final String REQUEST_ATTRIBUTE = "pulsestream.ingestion.producer";
}

