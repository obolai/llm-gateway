package llm.log;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Startup has one failure rule — one ERROR line, exit code 2, and the
 * exception handed back to throw — because a half-started service must never
 * serve. LOG_LEVEL itself follows the same rule when it cannot be parsed.
 */
class StartupFailuresTest {

    private static final Instant TIME = Instant.parse("2026-12-06T10:15:30.123Z");

    private final List<String> lines = new ArrayList<>();
    private final List<Integer> exits = new ArrayList<>();

    private StartupFailures failures() {
        Log bootstrap = Log.to("gateway", LogLevel.INFO, lines::add,
                Clock.fixed(TIME, ZoneOffset.UTC));
        return new StartupFailures(bootstrap, exits::add);
    }

    @Test
    void nullAndBlankLevelMeanInfo() {
        // Unset LOG_LEVEL is the default verbosity, never an error.
        for (String blank : new String[] {null, "  "}) {
            Log logger = failures().loggerFor(blank);
            logger.info("starting", "port", 8080);
            logger.debug("attempt_finished", "attempt", 1);
        }
        assertEquals(2, lines.size(), lines::toString);
        assertFalse(lines.get(0).contains("DEBUG"), lines.get(0));
        assertFalse(lines.get(1).contains("DEBUG"), lines.get(1));
        assertTrue(exits.isEmpty(), exits::toString);
    }

    @Test
    void aTrimmedLevelIsAppliedAndSharesTheSink() {
        // The service logger and the bootstrap line land in one stream, joined.
        Log logger = failures().loggerFor(" warn ");
        logger.info("starting", "port", 8080);
        logger.warn("route_refused", "detail", "provider not configured: deepseek");
        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.get(0).contains("\"level\":\"WARN\""), lines.get(0));
    }

    @Test
    void anInvalidLevelIsAStartupFailure() {
        // A bad LOG_LEVEL follows the one rule: line, exit 2, exception thrown.
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> failures().loggerFor("verbose"));
        assertEquals("LOG_LEVEL 'verbose' is not one of DEBUG, INFO, WARN, ERROR", e.getMessage());
        assertEquals(List.of(2), exits, exits::toString);
        assertEquals(1, lines.size(), lines::toString);
        assertEquals("{\"time\":\"2026-12-06T10:15:30.123Z\",\"level\":\"ERROR\","
                + "\"service\":\"gateway\",\"event\":\"startup_failed\","
                + "\"detail\":\"LOG_LEVEL 'verbose' is not one of DEBUG, INFO, WARN, ERROR\"}",
                lines.get(0));
    }

    @Test
    void failWritesTheExactLineExitsTwoAndReturnsTheException() {
        // The canonical startup failure, byte for byte, with its exit code.
        IllegalStateException e = failures().fail("LLM_PG_PASSWORD not set in postgres mode");
        assertNotNull(e);
        assertEquals("LLM_PG_PASSWORD not set in postgres mode", e.getMessage());
        assertEquals(List.of(2), exits, exits::toString);
        assertEquals(1, lines.size(), lines::toString);
        assertEquals("{\"time\":\"2026-12-06T10:15:30.123Z\",\"level\":\"ERROR\","
                + "\"service\":\"gateway\",\"event\":\"startup_failed\","
                + "\"detail\":\"LLM_PG_PASSWORD not set in postgres mode\"}", lines.get(0));
    }

    @Test
    void failWithAnExceptionAlsoCarriesErrorAndStack() {
        // The root cause travels with the line so the operator never re-runs it.
        IllegalStateException cause = new IllegalStateException("connection refused");
        failures().fail("schema migrations failed", cause);
        assertEquals(List.of(2), exits, exits::toString);
        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.get(0).contains("\"detail\":\"schema migrations failed\""), lines.get(0));
        assertTrue(lines.get(0).contains(
                "\"error\":\"java.lang.IllegalStateException: connection refused\""), lines.get(0));
        assertTrue(lines.get(0).contains("\"stack\":\"java.lang.IllegalStateException: "
                + "connection refused\\n\\tat "), lines.get(0));
    }

    @Test
    void theConvenienceConstructorBuildsARealLoggerWithoutExiting() {
        // Wiring the stderr logger must not produce output or an exit by
        // itself; only fail() ever exits.
        Log logger = new StartupFailures("gateway").loggerFor(null);
        assertFalse(logger.isDebugEnabled());
        assertTrue(exits.isEmpty(), exits::toString);
    }
}
