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
        UsageEvent event = new UsageEvent(
                "key-1", "session-9", "glm-4.6", "glm-4.6", "glm",
                1200L, 87L, 5000L, 0L,
                412L, 8210L, 200, "home", Instant.parse("2026-10-28T10:15:30Z"));

        String json = mapper.writeValueAsString(event);
        UsageEvent back = mapper.readValue(json, UsageEvent.class);

        assertEquals(event, back);
    }
}
