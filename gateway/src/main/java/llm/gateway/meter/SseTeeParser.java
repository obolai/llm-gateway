package llm.gateway.meter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Fed raw SSE chunk bytes as they stream past; extracts usage from
 * message_start and message_delta events. Buffers only until a line boundary,
 * so arbitrary chunk splits (including mid-multibyte) are safe: bytes are
 * decoded only as complete lines.
 */
public final class SseTeeParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream();
    private final StringBuilder dataEvent = new StringBuilder();
    private long inputTokens;
    private long outputTokens;
    private long cacheCreationTokens;
    private long cacheReadTokens;

    public void feed(byte[] chunk, int len) {
        for (int i = 0; i < len; i++) {
            int b = chunk[i];
            if (b == '\n') {
                onLine(lineBuffer.toString(StandardCharsets.UTF_8).stripTrailing());
                lineBuffer.reset();
            } else {
                lineBuffer.write(b);
            }
        }
    }

    private void onLine(String line) {
        if (line.isEmpty()) {
            dispatchEvent();
            dataEvent.setLength(0);
            return;
        }
        if (line.startsWith("data:")) {
            dataEvent.append(line, 5, line.length());
        }
        // event:/comment/other lines carry nothing the meter needs
    }

    private void dispatchEvent() {
        if (dataEvent.isEmpty()) {
            return;
        }
        try {
            JsonNode node = MAPPER.readTree(dataEvent.toString());
            String type = node.path("type").asText("");
            if ("message_start".equals(type)) {
                updateFromUsage(node.path("message").path("usage"));
            } else if ("message_delta".equals(type)) {
                updateFromUsage(node.path("usage"));
            }
        } catch (IOException e) {
            // A malformed event must never break the stream passing through
        }
    }

    /**
     * GLM delivers the complete usage block in message_delta (zeros in
     * message_start); Anthropic splits input into message_start and cumulative
     * output into message_delta. Latest-wins covers both dialects: a field the
     * frame omits keeps its current value.
     * (docs/notes/glm-usage-dialect.md)
     */
    private void updateFromUsage(JsonNode usage) {
        inputTokens = usage.path("input_tokens").asLong(inputTokens);
        outputTokens = usage.path("output_tokens").asLong(outputTokens);
        cacheCreationTokens = usage.path("cache_creation_input_tokens").asLong(cacheCreationTokens);
        cacheReadTokens = usage.path("cache_read_input_tokens").asLong(cacheReadTokens);
    }

    public UsageSnapshot snapshot() {
        return new UsageSnapshot(inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens);
    }
}
