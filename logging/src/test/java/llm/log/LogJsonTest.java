package llm.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rendered line is the contract: fixed key order, millisecond UTC
 * timestamps, escaped strings, error and stack last. Readers grep and join on
 * these bytes, so representative lines are pinned exactly.
 */
class LogJsonTest {

    private static final Instant TIME = Instant.parse("2026-12-06T10:15:30.123Z");

    @Test
    void rendersTheGoldenLine() {
        // The representative startup line, byte for byte — no spaces, fixed order.
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("models", 9);
        fields.put("version", "2026-12-03.1");
        String line = LogJson.serialize(
                new LogEvent(TIME, LogLevel.INFO, "gateway", "registry_loaded", fields, null));
        assertEquals("{\"time\":\"2026-12-06T10:15:30.123Z\",\"level\":\"INFO\","
                + "\"service\":\"gateway\",\"event\":\"registry_loaded\","
                + "\"models\":9,\"version\":\"2026-12-03.1\"}", line);
    }

    @Test
    void anInstantWithZeroMillisStillPrintsThreeDigits() {
        // Millisecond precision is fixed-width: a reader must never see …30Z.
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("port", 8080);
        String line = LogJson.serialize(new LogEvent(Instant.parse("2026-12-06T10:15:30Z"),
                LogLevel.INFO, "gateway", "listening", fields, null));
        assertEquals("{\"time\":\"2026-12-06T10:15:30.000Z\",\"level\":\"INFO\","
                + "\"service\":\"gateway\",\"event\":\"listening\",\"port\":8080}", line);
    }

    @Test
    void fieldsFollowMapOrderAndAMapValueRendersAsAnObject() {
        // The caller owns field order by inserting in order; a TreeMap value
        // carries its own key order, sorted by the map and not by us.
        Map<String, Object> providers = new TreeMap<>();
        providers.put("deepseek", "https://api.deepseek.com/anthropic");
        providers.put("glm", "https://open.bigmodel.cn/api/anthropic");
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("first", 1);
        fields.put("providers", providers);
        String line = LogJson.serialize(
                new LogEvent(TIME, LogLevel.INFO, "gateway", "listening", fields, null));
        int first = line.indexOf("\"first\":1");
        int deepseek = line.indexOf("\"deepseek\":\"https://api.deepseek.com/anthropic\"");
        int glm = line.indexOf("\"glm\":\"https://open.bigmodel.cn/api/anthropic\"");
        assertTrue(first >= 0 && deepseek > first && glm > deepseek, line);
    }

    @Test
    void errorAndStackComeLast() {
        // Diagnostics trail the named fields so a truncated line keeps its facts.
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("provider", "glm");
        fields.put("status", 500);
        IllegalStateException error = new IllegalStateException("boom");
        String line = LogJson.serialize(
                new LogEvent(TIME, LogLevel.ERROR, "gateway", "request", fields, error));
        int provider = line.indexOf("\"provider\":\"glm\"");
        int errorAt = line.indexOf("\"error\":\"java.lang.IllegalStateException: boom\"");
        int stackAt = line.indexOf("\"stack\":");
        assertTrue(provider >= 0 && errorAt > provider && stackAt > errorAt, line);
    }

    @Test
    void quotesAndNewlinesAreEscapedAndTheOutputStaysOneLine() {
        // One JSON object per physical line, whatever the payload contains.
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("detail", "say \"hi\"\nthen left");
        String line = LogJson.serialize(
                new LogEvent(TIME, LogLevel.WARN, "gateway", "route_refused", fields, null));
        assertTrue(line.contains("\"detail\":\"say \\\"hi\\\"\\nthen left\""), line);
        assertFalse(line.contains("\n"), line);
    }

    @Test
    void nonAsciiCharactersAreEscapedSoEveryLineIsAscii() throws IOException {
        // Whatever collects the lines reads bytes, and a raw non-ASCII character
        // would depend on the reader's charset. So a line is always pure ASCII:
        // the value escaped, and still whole when read back.
        String detail = "caf\u00e9 \u2028end";
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("detail", detail);
        String line = LogJson.serialize(
                new LogEvent(TIME, LogLevel.WARN, "gateway", "route_refused", fields, null));
        assertTrue(line.chars().allMatch(c -> c < 0x80), "not ASCII: " + line);
        assertEquals(detail, new ObjectMapper().readTree(line).path("detail").asText());
    }

    @Test
    void aStackWithACauseChainIsStillOneLine() {
        // A multi-line trace still renders into one physical line, causes and all.
        IllegalStateException error = new IllegalStateException("outer");
        error.initCause(new IOException("root"));
        String line = LogJson.serialize(
                new LogEvent(TIME, LogLevel.ERROR, "gateway", "request",
                        new LinkedHashMap<>(), error));
        assertTrue(line.contains("\"error\":\"java.lang.IllegalStateException: outer\""), line);
        assertTrue(line.contains("\\nCaused by: java.io.IOException: root"), line);
        assertTrue(line.contains("\\n\\tat "), line);
        assertFalse(line.contains("\n"), line);
    }

    @Test
    void aNullMessageExceptionRendersAsTheBareClassName() {
        // No ": null" ever appears in an error field.
        NullPointerException error = new NullPointerException();
        String line = LogJson.serialize(
                new LogEvent(TIME, LogLevel.ERROR, "gateway", "request",
                        new LinkedHashMap<>(), error));
        assertTrue(line.contains("\"error\":\"java.lang.NullPointerException\""), line);
        assertFalse(line.contains("NullPointerException:"), line);
    }

    private static final class UntraceableException extends RuntimeException {
        @Override
        public StackTraceElement[] getStackTrace() {
            throw new UnsupportedOperationException("no trace");
        }
    }

    @Test
    void aVerbatimValueIsWrittenWholeWhileAPlainStringIsStillCut() throws IOException {
        // The length cut guards against accidental long values reaching a
        // line. A caller holding an explicit, sanctioned bound for its text
        // marks it Verbatim and the renderer writes it whole — so both are
        // pinned: the guard holds for plain strings and waives only for the
        // marked kind.
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("plain", "p".repeat(1_500));
        fields.put("whole", new Verbatim("s".repeat(1_500)));
        String line = LogJson.serialize(
                new LogEvent(TIME, LogLevel.DEBUG, "gateway", "request", fields, null));

        JsonNode node = new ObjectMapper().readTree(line);
        assertEquals("p".repeat(1_000) + "…", node.path("plain").asText(), line);
        assertEquals("s".repeat(1_500), node.path("whole").asText(), line);
    }

    @Test
    void aNullEventIsRefusedNotRendered() {
        // The fallback line still needs an event to take its time and service
        // from, so there is nothing to render for a null one: the caller's
        // bug is refused instead of written as a line.
        assertThrows(NullPointerException.class, () -> LogJson.serialize(null));
    }

    @Test
    void aLineThatCannotBeRenderedIsReplacedByTheFallbackLine() {
        // Whatever breaks rendering, the caller still gets one complete line
        // and never an exception: logging cannot become the failure mode.
        String line = assertDoesNotThrow(() -> LogJson.serialize(new LogEvent(TIME,
                LogLevel.ERROR, "gateway", "request", new LinkedHashMap<>(),
                new UntraceableException())));
        assertEquals("{\"time\":\"2026-12-06T10:15:30.123Z\",\"level\":\"ERROR\","
                + "\"service\":\"gateway\",\"event\":\"log_line_failed\"}", line);
    }
}
