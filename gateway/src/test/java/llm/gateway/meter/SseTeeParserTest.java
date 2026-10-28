package llm.gateway.meter;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SseTeeParserTest {

    private static void feed(SseTeeParser parser, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        parser.feed(bytes, bytes.length);
    }

    @Test
    void accumulatesUsageFromMessageStartAndDelta() {
        SseTeeParser parser = new SseTeeParser();
        feed(parser, "event: message_start\n");
        feed(parser, "data: {\"type\":\"message_start\",\"message\":{\"usage\":");
        feed(parser, "{\"input_tokens\":1200,\"cache_creation_input_tokens\":5000,\"cache_read_input_tokens\":0}}}\n\n");
        feed(parser, "event: message_delta\n");
        feed(parser, "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":87}}\n\n");

        UsageSnapshot snapshot = parser.snapshot();
        assertEquals(1200L, snapshot.inputTokens());
        assertEquals(87L, snapshot.outputTokens());
        assertEquals(5000L, snapshot.cacheCreationTokens());
        assertEquals(0L, snapshot.cacheReadTokens());
    }

    @Test
    void outputTokensAreCumulativeTakeLatest() {
        SseTeeParser parser = new SseTeeParser();
        feed(parser, "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":10}}\n\n");
        feed(parser, "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":42}}\n\n");
        feed(parser, "data: {\"type\":\"message_stop\"}\n\n");

        assertEquals(42L, parser.snapshot().outputTokens());
    }

    @Test
    void ignoresNonDataAndEventLinesAndCrlf() {
        SseTeeParser parser = new SseTeeParser();
        feed(parser, ": keep-alive comment\r\n");
        feed(parser, "event: message_start\r\n");
        feed(parser, "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":5,\"output_tokens\":0}}}\r\n\r\n");

        assertEquals(5L, parser.snapshot().inputTokens());
    }

    @Test
    void glmDialectCarriesRealUsageInMessageDelta() {
        // Observed live 2026-10-28: GLM sends zeros in message_start and the
        // complete usage block in message_delta (docs/notes/glm-usage-dialect.md).
        SseTeeParser parser = new SseTeeParser();
        feed(parser, "event: message_start\n");
        feed(parser, "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":0,\"output_tokens\":0}}}\n\n");
        feed(parser, "event: ping\ndata: {\"type\":\"ping\"}\n\n");
        feed(parser, "event: message_delta\n");
        feed(parser, "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"},"
                + "\"usage\":{\"input_tokens\":24,\"output_tokens\":32,\"cache_read_input_tokens\":0,"
                + "\"server_tool_use\":{\"web_search_requests\":0},\"service_tier\":\"standard\"}}\n\n");

        UsageSnapshot snapshot = parser.snapshot();
        assertEquals(24L, snapshot.inputTokens());
        assertEquals(32L, snapshot.outputTokens());
        assertEquals(0L, snapshot.cacheCreationTokens());
        assertEquals(0L, snapshot.cacheReadTokens());
    }
}
