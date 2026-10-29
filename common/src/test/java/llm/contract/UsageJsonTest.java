package llm.contract;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UsageJsonTest {

    @Test
    void serializesInstantAsIso8601() {
        UsageEvent event = new UsageEvent("7", "s1", "glm-4.6", "glm-4.6", "glm",
                10, 20, 30, 40, 5, 100, 200, "home", Instant.parse("2026-10-28T10:15:30Z"));
        String json = UsageJson.serialize(event);
        assertTrue(json.contains("\"ts\":\"2026-10-28T10:15:30Z\""), json);
        assertTrue(json.contains("\"keyId\":\"7\""), json);
    }

    @Test
    void neverThrowsOnFailure() {
        // serialize(null) must not throw: the stdout sink sits on the request path
        String json = UsageJson.serialize(null);
        assertEquals("{\"error\":\"usage serialization failed\"}", json);
    }
}
