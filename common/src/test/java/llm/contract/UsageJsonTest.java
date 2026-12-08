package llm.contract;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UsageJsonTest {

    @Test
    void serializesEveryComponentInOrder() {
        // The whole line, byte for byte: a consumer of the stdout stream keys on
        // the order and the names, and the instant must stay ISO-8601 rather
        // than degrade to a number. The request id is additive, so it is last.
        UsageEvent event = new UsageEvent("7", "s1", "glm-4.6", "glm-4.6", "glm",
                10, 20, 30, 40, 5, 100, 200, "home", Instant.parse("2026-10-28T10:15:30Z"),
                "req_0f1e2d3c4b5a69788796a5b4c3d2e1f0");
        String json = UsageJson.serialize(event);
        assertEquals("{\"keyId\":\"7\",\"sessionId\":\"s1\",\"logicalModel\":\"glm-4.6\","
                + "\"providerModel\":\"glm-4.6\",\"provider\":\"glm\",\"inputTokens\":10,"
                + "\"outputTokens\":20,\"cacheCreationTokens\":30,\"cacheReadTokens\":40,"
                + "\"ttftMs\":5,\"latencyMs\":100,\"status\":200,\"routeReason\":\"home\","
                + "\"ts\":\"2026-10-28T10:15:30Z\","
                + "\"requestId\":\"req_0f1e2d3c4b5a69788796a5b4c3d2e1f0\"}", json);
    }

    @Test
    void neverThrowsOnFailure() {
        // serialize(null) must not throw: the stdout sink sits on the request path
        String json = UsageJson.serialize(null);
        assertEquals("{\"error\":\"usage serialization failed\"}", json);
    }
}
