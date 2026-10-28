package llm.gateway.meter;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JsonUsageParserTest {

    @Test
    void readsUsageFromCompleteResponseBody() {
        String body = "{\"id\":\"msg_1\",\"usage\":{\"input_tokens\":33,\"output_tokens\":12,"
                + "\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":4400}}";
        UsageSnapshot snapshot = JsonUsageParser.parse(body.getBytes(StandardCharsets.UTF_8));
        assertEquals(33L, snapshot.inputTokens());
        assertEquals(12L, snapshot.outputTokens());
        assertEquals(4400L, snapshot.cacheReadTokens());
    }

    @Test
    void missingUsageYieldsZerosNotFailure() {
        UsageSnapshot snapshot = JsonUsageParser.parse("{\"id\":\"msg_1\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(new UsageSnapshot(0, 0, 0, 0), snapshot);
    }
}
