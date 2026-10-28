package llm.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import llm.contract.UsageEvent;

/** Shared mapper for usage-event JSON lines (stdout now, Redis Streams in phase 6). */
public final class UsageJson {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private UsageJson() {
    }

    public static String serialize(UsageEvent event) {
        try {
            return MAPPER.writeValueAsString(event);
        } catch (Exception e) {
            return "{\"error\":\"usage serialization failed\"}";
        }
    }
}
