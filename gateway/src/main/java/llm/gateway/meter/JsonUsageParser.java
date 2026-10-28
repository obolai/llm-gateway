package llm.gateway.meter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;

/** Usage from a complete non-streaming response body. */
public final class JsonUsageParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonUsageParser() {
    }

    public static UsageSnapshot parse(byte[] completeBody) {
        try {
            JsonNode usage = MAPPER.readTree(completeBody).path("usage");
            if (usage.isMissingNode()) {
                return UsageSnapshot.ZERO;
            }
            return new UsageSnapshot(
                    usage.path("input_tokens").asLong(0),
                    usage.path("output_tokens").asLong(0),
                    usage.path("cache_creation_input_tokens").asLong(0),
                    usage.path("cache_read_input_tokens").asLong(0));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
