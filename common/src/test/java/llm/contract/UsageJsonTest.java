package llm.contract;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UsageJsonTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void theKnownPropertiesAreExactlyTheRecordComponents() {
        // The strict gate hand-lists the field names; a component added to
        // UsageEvent without this list is a consumer that rejects every event
        // from the newer gateway — this pin turns that drift into a red test.
        Set<String> components = Arrays.stream(UsageEvent.class.getRecordComponents())
                .map(RecordComponent::getName)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        assertEquals(components, UsageJson.PROPERTIES);
    }

    @Test
    void serializesEveryComponentInOrder() {
        // The whole line, byte for byte: a consumer of the usage-event stream
        // keys on the order and the names, and the instant must stay ISO-8601
        // rather than degrade to a number. The request id is additive, so it
        // is last; the team, cost, and price-book version sit just before it.
        UsageEvent event = new UsageEvent("7", "s1", "glm-4.6", "glm-4.6", "glm",
                10, 20, 30, 40, 5, 100, 200, "home", Instant.parse("2026-10-28T10:15:30Z"),
                3, 123456L, "2026-12-10.1", "req_0f1e2d3c4b5a69788796a5b4c3d2e1f0");
        String json = UsageJson.serialize(event);
        assertEquals("{\"keyId\":\"7\",\"sessionId\":\"s1\",\"logicalModel\":\"glm-4.6\","
                + "\"providerModel\":\"glm-4.6\",\"provider\":\"glm\",\"inputTokens\":10,"
                + "\"outputTokens\":20,\"cacheCreationTokens\":30,\"cacheReadTokens\":40,"
                + "\"ttftMs\":5,\"latencyMs\":100,\"status\":200,\"routeReason\":\"home\","
                + "\"ts\":\"2026-10-28T10:15:30Z\",\"teamId\":3,\"costMicros\":123456,"
                + "\"priceBookVersion\":\"2026-12-10.1\","
                + "\"requestId\":\"req_0f1e2d3c4b5a69788796a5b4c3d2e1f0\"}", json);
    }

    @Test
    void serializesUnpricedCostAsJsonNullNotOmitted() {
        // A null cost means the request could not be priced; dropping the
        // field would make "unpriced" indistinguishable from an old producer.
        UsageEvent event = new UsageEvent("7", "s1", "glm-4.6", "glm-4.6", "glm",
                10, 20, 30, 40, 5, 100, 200, "home", Instant.parse("2026-10-28T10:15:30Z"),
                3, null, "2026-12-10.1", "req_0f1e2d3c4b5a69788796a5b4c3d2e1f0");
        String json = UsageJson.serialize(event);
        assertTrue(json.contains("\"costMicros\":null"), json);
        assertTrue(json.contains("\"teamId\":3"), json);
        assertTrue(json.contains("\"priceBookVersion\":\"2026-12-10.1\""), json);
    }

    @Test
    void roundTripsPricedAndUnpricedEvents() throws Exception {
        UsageEvent priced = new UsageEvent("7", "s1", "glm-4.6", "glm-4.6", "glm",
                10, 20, 30, 40, 5, 100, 200, "home", Instant.parse("2026-10-28T10:15:30Z"),
                3, 987654321L, "2026-12-10.1", "req_0f1e2d3c4b5a69788796a5b4c3d2e1f0");
        assertEquals(priced, mapper.readValue(UsageJson.serialize(priced), UsageEvent.class));

        UsageEvent unpriced = new UsageEvent("9", null, "glm-4.6", "glm-4.6", "glm",
                1, 2, 3, 4, -1, 50, 502, "failover", Instant.parse("2026-10-28T10:15:30Z"),
                4, null, "2026-12-10.1", "req_ffffffffffffffffffffffffffffffff");
        assertEquals(unpriced, mapper.readValue(UsageJson.serialize(unpriced), UsageEvent.class));
    }

    @Test
    void neverThrowsOnFailure() {
        // serialize(null) must not throw: the sink sits on the request path
        String json = UsageJson.serialize(null);
        assertEquals("{\"error\":\"usage serialization failed\"}", json);
    }

    @Test
    void deserializeRoundTripsWhatSerializeWrites() {
        UsageEvent priced = new UsageEvent("7", "s1", "glm-4.6", "glm-4.6", "glm",
                10, 20, 30, 40, 5, 100, 200, "home", Instant.parse("2026-10-28T10:15:30Z"),
                3, 987654321L, "2026-12-10.1", "req_0f1e2d3c4b5a69788796a5b4c3d2e1f0");
        assertEquals(priced, UsageJson.deserialize(UsageJson.serialize(priced)));

        // Every nullable at its null: unpriced, sessionless, no first byte.
        UsageEvent sparse = new UsageEvent("9", null, "glm-4.6", "glm-4.6", "glm",
                1, 2, 3, 4, -1, 50, 502, "failover", Instant.parse("2026-10-28T10:15:30Z"),
                4, null, "2026-12-10.1", "req_ffffffffffffffffffffffffffffffff");
        assertEquals(sparse, UsageJson.deserialize(UsageJson.serialize(sparse)));
    }

    @Test
    void deserializeRejectsBodiesThatAreNotOneJsonObject() {
        // The stream is append-only and untyped: anything can land in the
        // event field, and the consumer's only move is to refuse it.
        assertThrows(IllegalArgumentException.class, () -> UsageJson.deserialize(null));
        for (String bad : List.of("", "   ", "not json", "{\"keyId\":", "[1,2]", "42")) {
            assertThrows(IllegalArgumentException.class, () -> UsageJson.deserialize(bad), () -> "accepted: " + bad);
        }
    }

    @Test
    void deserializeRejectsAnUnknownField() {
        // A field this codec does not know means a producer from another
        // version; guessing its meaning would write a row nobody defined.
        UsageEvent event = new UsageEvent("7", "s1", "glm-4.6", "glm-4.6", "glm",
                10, 20, 30, 40, 5, 100, 200, "home", Instant.parse("2026-10-28T10:15:30Z"),
                3, 123456L, "2026-12-10.1", "req_0f1e2d3c4b5a69788796a5b4c3d2e1f0");
        String json = UsageJson.serialize(event).replace("\"requestId\"",
                "\"surprise\":1,\"requestId\"");
        assertThrows(IllegalArgumentException.class, () -> UsageJson.deserialize(json));
    }

    @Test
    void deserializeRejectsAMissingField() {
        // A missing field is not a default: a row written without it would
        // invent a zero cost or an empty model name.
        UsageEvent event = new UsageEvent("7", "s1", "glm-4.6", "glm-4.6", "glm",
                10, 20, 30, 40, 5, 100, 200, "home", Instant.parse("2026-10-28T10:15:30Z"),
                3, 123456L, "2026-12-10.1", "req_0f1e2d3c4b5a69788796a5b4c3d2e1f0");
        for (String marker : List.of("\"costMicros\":123456,", ",\"teamId\":3", "\"status\":200")) {
            String json = UsageJson.serialize(event).replace(marker, "");
            assertThrows(IllegalArgumentException.class, () -> UsageJson.deserialize(json),
                    () -> "accepted a body missing " + marker);
        }
    }
}
