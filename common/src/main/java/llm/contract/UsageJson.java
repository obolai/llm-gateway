package llm.contract;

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
        if (event == null) {
            // Jackson writes "null" for a null value instead of throwing; the
            // request-path sink wants a self-describing line, never "null".
            return "{\"error\":\"usage serialization failed\"}";
        }
        try {
            return MAPPER.writeValueAsString(event);
        } catch (Exception e) {
            return "{\"error\":\"usage serialization failed\"}";
        }
    }
}
