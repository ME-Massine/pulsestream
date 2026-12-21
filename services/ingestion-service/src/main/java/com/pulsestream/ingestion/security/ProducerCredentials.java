package com.pulsestream.ingestion.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

final class ProducerCredentials {

    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final List<Credential> credentials;

    private ProducerCredentials(List<Credential> credentials) {
        this.credentials = List.copyOf(credentials);
    }

    static ProducerCredentials load(Path path) {
        try (var input = Files.newInputStream(path)) {
            var registry = JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build()
                    .readValue(input, Registry.class);
            return validate(registry);
        } catch (IOException | RuntimeException ex) {
            // Configuration parsing exceptions can contain Secret contents.
            throw new IllegalStateException("Invalid ingestion producer credential registry");
        }
    }

    private static ProducerCredentials validate(Registry registry) {
        if (registry == null || registry.credentials() == null || registry.credentials().isEmpty()) {
            throw new IllegalArgumentException("Credential registry is empty");
        }

        Set<String> digests = new HashSet<>();
        return new ProducerCredentials(registry.credentials().stream().map(entry -> {
            if (entry == null || !validIdentity(entry.tenantId()) || !validIdentity(entry.source())
                    || entry.sha256() == null || !DIGEST.matcher(entry.sha256()).matches()
                    || !digests.add(entry.sha256())) {
                throw new IllegalArgumentException("Invalid or duplicate credential");
            }
            return new Credential(HexFormat.of().parseHex(entry.sha256()),
                    new ProducerIdentity(entry.tenantId(), entry.source()));
        }).toList());
    }

    private static boolean validIdentity(String value) {
        // The existing Kafka ordering key trims tenant IDs.
        return value != null && !value.isBlank() && value.equals(value.strip()) && value.equals(value.trim());
    }

    ProducerIdentity authenticate(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }

        String token = authorization.substring(7);
        if (!TOKEN.matcher(token).matches()
                || !Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(token))
                        .equals(token)) {
            return null;
        }

        byte[] suppliedDigest = sha256(token);
        ProducerIdentity identity = null;
        for (Credential credential : credentials) {
            if (MessageDigest.isEqual(credential.digest(), suppliedDigest)) {
                identity = credential.identity();
            }
        }
        return identity;
    }

    static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record Registry(List<RegistryEntry> credentials) {}
    private record RegistryEntry(String sha256, String tenantId, String source) {}
    private record Credential(byte[] digest, ProducerIdentity identity) {}
}
