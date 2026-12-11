package llm.contract;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UsageEventTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void serializesToReadableJsonAndBack() throws Exception {
        // Every component survives a round trip through the JSON the gateway
        // prints, the request id included: it is what joins a usage record to
        // its request's log line.
        UsageEvent event = new UsageEvent(
                "key-1", "session-9", "glm-4.6", "glm-4.6", "glm",
                1200L, 87L, 5000L, 0L,
                412L, 8210L, 200, "home", Instant.parse("2026-10-28T10:15:30Z"),
                2L, 4321L, "2026-12-10.1", "req_0f1e2d3c4b5a69788796a5b4c3d2e1f0");

        String json = mapper.writeValueAsString(event);
        UsageEvent back = mapper.readValue(json, UsageEvent.class);

        assertEquals(event, back);
    }
}
