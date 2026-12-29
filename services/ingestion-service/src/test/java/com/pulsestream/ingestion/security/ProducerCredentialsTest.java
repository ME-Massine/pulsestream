package com.pulsestream.ingestion.security;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class ProducerCredentialsTest {

    @TempDir
    Path dir;

    @Test
    void rejectsInvalidRegistriesWithoutReportingContents() throws Exception {
        Path file = dir.resolve("credentials.json");
        assertThatIllegalStateException().isThrownBy(() -> ProducerCredentials.load(file));
        String hash = HexFormat.of().formatHex(ProducerCredentials.sha256("test"));
        String validEntry = """
                {"sha256":"%s","tenantId":"tenant","source":"gateway"}""".formatted(hash);
        for (String content : new String[] {"null", "{}", "{broken-sensitive-json", "{\"credentials\":[]}",
                registry("null"), registry(validEntry.replace("tenant\"", " tenant\"")),
                registry(validEntry.replace("gateway", "")), registry(validEntry.replace(hash, "invalid")),
                registry(validEntry + "," + validEntry), registry(validEntry) + "{}", registry(validEntry)
                        .replace("\"source\"", "\"source\":\"duplicate\",\"source\"")}) {
            Files.writeString(file, content);
            assertThatIllegalStateException().isThrownBy(() -> ProducerCredentials.load(file))
                    .withMessage("Invalid ingestion producer credential registry").withNoCause();
        }
    }

    private String registry(String entries) {
        return "{\"credentials\":[" + entries + "]}";
    }
}
