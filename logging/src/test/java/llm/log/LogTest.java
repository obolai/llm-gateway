package llm.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The logger's own behavior: thresholds decide before anything is built,
 * context is immutable and explicit, and a malformed call or a dead sink can
 * never break the caller — these are the properties every line depends on.
 */
class LogTest {

    private static final Instant TIME = Instant.parse("2026-12-06T10:15:30.123Z");

    /** Counts instant() reads so a test can prove a line was never even built. */
    private static final class CountingClock extends Clock {
        private final Instant fixed;
        private int reads;

        CountingClock(Instant fixed) {
            this.fixed = fixed;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            reads++;
            return fixed;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<String> lines = new ArrayList<>();
    private final CountingClock clock = new CountingClock(TIME);

    private Log logger(LogLevel threshold) {
        return Log.to("gateway", threshold, lines::add, clock);
    }

    @Test
    void aBelowThresholdLineIsNeitherWrittenNorBuilt() {
        // A hidden line costs nothing: zero sink calls and zero clock reads.
        Log logger = logger(LogLevel.INFO);
        assertFalse(logger.isDebugEnabled());
        logger.debug("attempt_finished", "attempt", 1, "attemptMs", 12);
        assertTrue(lines.isEmpty(), lines::toString);
        assertEquals(0, clock.reads, "the clock must not be read for a hidden line");

        Log debug = logger(LogLevel.DEBUG);
        assertTrue(debug.isDebugEnabled());
    }

    @Test
    void withReturnsADistinctLoggerAndLinesNeverShareFields() {
        // Context is explicit and immutable: each logger sees only its own bindings.
        Log base = logger(LogLevel.INFO);
        Log requestScoped = base.with("requestId", "req_0123456789abcdef0123456789abcdef");
        Log sessionScoped = base.with("sessionId", "s1");
        assertNotSame(base, requestScoped);
        assertNotSame(requestScoped, sessionScoped);

        base.info("plain");
        requestScoped.info("request_started");
        sessionScoped.info("session_seen");

        assertFalse(lines.get(0).contains("requestId"), lines.get(0));
        assertFalse(lines.get(0).contains("sessionId"), lines.get(0));
        assertTrue(lines.get(1).contains("\"requestId\":\"req_0123456789abcdef0123456789abcdef\""),
                lines.get(1));
        assertFalse(lines.get(1).contains("sessionId"), lines.get(1));
        assertTrue(lines.get(2).contains("\"sessionId\":\"s1\""), lines.get(2));
        assertFalse(lines.get(2).contains("requestId"), lines.get(2));
    }

    @Test
    void aBoundFieldPrecedesTheCallFieldsByteForByte() {
        // One link of the key-order chain pinned exactly: a with()-bound field
        // lands after the identity keys and before every call field, so a
        // swapped merge order cannot pass.
        Log logger = logger(LogLevel.INFO).with("keyId", "9");
        logger.warn("route_refused", "detail", "provider not configured: deepseek");
        assertEquals(1, lines.size(), lines::toString);
        assertEquals("{\"time\":\"2026-12-06T10:15:30.123Z\",\"level\":\"WARN\","
                + "\"service\":\"gateway\",\"event\":\"route_refused\","
                + "\"keyId\":\"9\",\"detail\":\"provider not configured: deepseek\"}",
                lines.get(0));
    }

    @Test
    void withThresholdKeepsTheSinkAndTheBoundFields() {
        // Retuning verbosity keeps everything else about the logger.
        Log info = logger(LogLevel.INFO).with("keyId", "9");
        Log warn = info.withThreshold(LogLevel.WARN);
        warn.warn("route_refused", "detail", "provider not configured: deepseek");
        info.info("visible");

        assertEquals(2, lines.size(), lines::toString);
        assertTrue(lines.get(0).contains("\"keyId\":\"9\""), lines.get(0));
        assertTrue(lines.get(0).contains("\"level\":\"WARN\""), lines.get(0));
        assertTrue(lines.get(1).contains("\"level\":\"INFO\""), lines.get(1));
    }

    @Test
    void withThresholdAtDebugUnhidesDebugLines() {
        // The threshold hides; lowering it reveals, through the same sink.
        Log debug = logger(LogLevel.INFO).withThreshold(LogLevel.DEBUG);
        debug.debug("attempt_finished", "attempt", 2);
        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.get(0).contains("\"level\":\"DEBUG\""), lines.get(0));
    }

    @Test
    void aNullValueOmitsItsKey() {
        // Absent is absent: never a JSON null, never the key at all.
        logger(LogLevel.INFO).info("request", "ttftMs", null, "status", 200);
        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.get(0).contains("\"status\":200"), lines.get(0));
        assertFalse(lines.get(0).contains("ttftMs"), lines.get(0));
        assertFalse(lines.get(0).contains("null"), lines.get(0));
    }

    @Test
    void aOneLevelMapOfScalarsIsAccepted() {
        // Endpoint maps are the one structured value a line may carry.
        Map<String, Object> providers = new LinkedHashMap<>();
        providers.put("glm", "https://open.bigmodel.cn/api/anthropic");
        providers.put("deepseek", "https://api.deepseek.com/anthropic");
        logger(LogLevel.INFO).info("listening", "port", 8080, "providers", providers);
        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.get(0).contains("\"providers\":{\"glm\":\"https://open.bigmodel.cn/api/anthropic\""
                + ",\"deepseek\":\"https://api.deepseek.com/anthropic\"}"), lines.get(0));
    }

    @Test
    void unpairedArgumentsLeaveExactlyOneFallbackLine() {
        // A key with no value would corrupt the line: it is replaced, not thrown.
        assertOneFallback(() -> logger(LogLevel.INFO).info("request", "status"),
                "key/value arguments do not pair up");
    }

    @Test
    void anInvalidEventIdLeavesExactlyOneFallbackLine() {
        // Event ids are stable identifiers; a sentence in that slot breaks the greps.
        assertOneFallback(() -> logger(LogLevel.INFO).info("Request Done", "status", 200),
                "event id 'Request Done' must match [a-z][a-z0-9_]*");
    }

    @Test
    void aNonScalarValueLeavesExactlyOneFallbackLine() {
        // Free-form objects are not loggable metadata; they are rejected, not mangled.
        assertOneFallback(() -> logger(LogLevel.INFO).info("request", "body", new Object()),
                "value for key 'body' must be a String, Number, Boolean");
    }

    @Test
    void aSinkThatThrowsDoesNotPropagate() {
        // A dead sink cannot be reported through itself; the caller proceeds.
        Consumer<String> dead = line -> {
            throw new IllegalStateException("sink is closed");
        };
        Log logger = Log.to("gateway", LogLevel.INFO, dead, clock);
        assertDoesNotThrow(() -> logger.info("request", "status", 200));
    }

    private static final class UntraceableException extends RuntimeException {
        @Override
        public StackTraceElement[] getStackTrace() {
            throw new UnsupportedOperationException("no trace");
        }
    }

    @Test
    void aCallThatCannotBeSerializedLeavesExactlyOneFallbackLineAndRaisesNothing() {
        // Whatever breaks rendering, the call still leaves one complete line.
        assertDoesNotThrow(() -> logger(LogLevel.ERROR)
                .error("request", new UntraceableException(), "status", 500));
        assertEquals(1, lines.size(), lines::toString);
        assertEquals("{\"time\":\"2026-12-06T10:15:30.123Z\",\"level\":\"ERROR\","
                + "\"service\":\"gateway\",\"event\":\"log_line_failed\"}", lines.get(0));
    }

    @Test
    void serviceNamesAreValidatedAtConstruction() {
        // The name stamps every line; a wrong one is a wiring bug, caught early.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Log.to("Gateway", LogLevel.INFO, lines::add, clock));
        assertTrue(e.getMessage().contains("[a-z][a-z0-9-]*"), e.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> Log.toStderr("control plane", LogLevel.INFO));
    }

    @Test
    void toStderrBuildsTheServiceLogger() {
        // Constructing writes nothing; it only wires the sink and the clock.
        Log logger = Log.toStderr("gateway", LogLevel.INFO);
        assertFalse(logger.isDebugEnabled());
    }

    @Test
    void aNullLevelLeavesExactlyOneFallbackLineAndRaisesNothing() {
        // No argument of a log call may throw out of the logger; a null level
        // is a malformed call like any other and takes the fallback path.
        assertOneFallback(() -> logger(LogLevel.INFO).log(null, "request", null, "status", 200),
                "level must not be null");
    }

    @Test
    void aNullThresholdFailsAtConstructionNotAtTheFirstCall() {
        // A logger without a threshold is a wiring bug: fail when it is built,
        // never at request time.
        assertThrows(NullPointerException.class,
                () -> Log.to("gateway", null, lines::add, clock));
    }

    @Test
    void aLongFieldValueIsCutToOneThousandCharacters() throws IOException {
        // A line is bounded. Text handed to the logger may be a client's — a
        // path, a model name — so anything over 1,000 characters is cut there
        // and marked with an ellipsis.
        logger(LogLevel.INFO).info("request", "path", "x".repeat(5_000));
        assertEquals("x".repeat(1_000) + "…", oneLine().path("path").asText());
    }

    @Test
    void aThousandCharacterValueIsLeftWhole() throws IOException {
        // The cap cuts only what exceeds it: exactly 1,000 characters is
        // written as it came.
        logger(LogLevel.INFO).info("request", "path", "x".repeat(1_000));
        assertEquals("x".repeat(1_000), oneLine().path("path").asText());
    }

    @Test
    void aBoundFieldIsCutLikeACallField() throws IOException {
        // A bound field rides every line a logger writes, so it is bounded
        // by the same rule as the fields of a single call.
        logger(LogLevel.INFO).with("model", "m".repeat(5_000)).info("request");
        assertEquals("m".repeat(1_000) + "…", oneLine().path("model").asText());
    }

    @Test
    void aLongErrorMessageIsCutAndItsStackIsNot() throws IOException {
        // An exception's message is quoted whole, by whoever threw it, so it
        // is cut like any other text. The stack is the trail an operator
        // follows to the cause, and is written in full.
        String message = "e".repeat(5_000);
        logger(LogLevel.ERROR).error("request", new IllegalStateException(message), "status", 500);
        JsonNode line = oneLine();
        assertEquals(("java.lang.IllegalStateException: " + message).substring(0, 1_000) + "…",
                line.path("error").asText());
        assertTrue(line.path("stack").asText().startsWith(
                "java.lang.IllegalStateException: " + message + "\n\tat "), line.path("stack").asText());
    }

    @Test
    void aLongStringInsideAMapIsCutToo() throws IOException {
        // A map field carries strings of its own; the bound holds inside it.
        logger(LogLevel.INFO).info("listening", "providers", Map.of("glm", "u".repeat(5_000)));
        assertEquals("u".repeat(1_000) + "…", oneLine().path("providers").path("glm").asText());
    }

    private JsonNode oneLine() throws IOException {
        assertEquals(1, lines.size(), lines::toString);
        return JSON.readTree(lines.get(0));
    }

    private void assertOneFallback(Runnable call, String detailNeedle) {
        assertDoesNotThrow(call::run);
        assertEquals(1, lines.size(), lines::toString);
        String line = lines.get(0);
        assertTrue(line.contains("\"event\":\"log_line_failed\""), line);
        assertTrue(line.contains("\"level\":\"ERROR\""), line);
        assertTrue(line.contains(detailNeedle), line);
    }
}
