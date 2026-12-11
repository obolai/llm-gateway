package llm.gateway;

import llm.test.SourceScan;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The log line's length cut can be waived only by a caller that owns a
 * sanctioned bound for its text — the debug-body cap is the one such rule.
 * This gate pins that claim where its caller lives: in this module's shipped
 * sources, {@code new Verbatim(} appears in the body debugger and nowhere
 * else, comments included.
 */
class VerbatimCallersTest {

    private static final Map<String, Integer> EXPECTED =
            Map.of("llm/gateway/body/DebugBodies.java new Verbatim(", 1);

    @Test
    void verbatimIsConstructedOnlyByTheBodyDebugger() throws IOException {
        Map<String, Integer> actual = SourceScan.tokenInMainSources("new Verbatim(");
        assertEquals(EXPECTED, actual,
                () -> "new Verbatim( under src/main/java (comments count): " + actual);
    }
}
