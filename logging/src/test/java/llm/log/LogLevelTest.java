package llm.log;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LOG_LEVEL is read once at startup and must never be guessed at: every
 * accepted spelling is pinned here, and anything else is a hard error with a
 * message that names the value and the accepted set.
 */
class LogLevelTest {

    @Test
    void parsesAllFourNamesInBothCasesAndPadded() {
        // Every accepted spelling: an operator may write any case, with slack.
        for (LogLevel level : LogLevel.values()) {
            assertEquals(level, LogLevel.parse(level.name()), level.name());
            assertEquals(level, LogLevel.parse(level.name().toLowerCase()), level.name());
            assertEquals(level, LogLevel.parse(level.name().toUpperCase()), level.name());
            assertEquals(level, LogLevel.parse("  " + level.name().toLowerCase() + "  "),
                    level.name());
        }
    }

    @Test
    void nullEmptyAndBlankMeanInfo() {
        // Unset and blank are deployment defaults, not errors.
        assertEquals(LogLevel.INFO, LogLevel.parse(null));
        assertEquals(LogLevel.INFO, LogLevel.parse(""));
        assertEquals(LogLevel.INFO, LogLevel.parse("   "));
    }

    @Test
    void unknownValueIsRejectedWithTheExactMessage() {
        // A bad value names itself and the accepted set, so the fix is obvious.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LogLevel.parse("verbose"));
        assertEquals("LOG_LEVEL 'verbose' is not one of DEBUG, INFO, WARN, ERROR", e.getMessage());
    }

    @Test
    void aLongRejectedValueIsQuotedOnlyInPart() {
        // The rejected value reaches the operator through a startup line, and
        // a mis-pasted value may be a secret: the message quotes its first 64
        // characters and no more.
        String value = "x".repeat(70) + "SENTINEL_LEVEL_TAIL_5c1d";
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LogLevel.parse(value));
        assertEquals("LOG_LEVEL '" + "x".repeat(64) + "…' is not one of DEBUG, INFO, WARN, ERROR",
                e.getMessage());
        assertFalse(e.getMessage().contains("SENTINEL_LEVEL_TAIL_5c1d"), e.getMessage());
    }

    @Test
    void nonAsciiLettersNeverFoldOntoALevelName() {
        // Turkish dotless "i" uppercases onto ASCII "I"; only ASCII case
        // folding counts, so this must be a configuration error.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LogLevel.parse("ınfo"));
        assertEquals("LOG_LEVEL 'ınfo' is not one of DEBUG, INFO, WARN, ERROR", e.getMessage());
    }

    @Test
    void aThresholdAdmitsItsOwnLevelAndEveryMoreSevereOne() {
        // The whole threshold-by-level table: WARN hides INFO and DEBUG, etc.
        boolean[][] admitted = new boolean[LogLevel.values().length][LogLevel.values().length];
        for (LogLevel threshold : LogLevel.values()) {
            for (LogLevel level : LogLevel.values()) {
                admitted[threshold.ordinal()][level.ordinal()] = threshold.admits(level);
            }
        }
        // Rows are thresholds, columns are levels, DEBUG..ERROR left to right.
        assertTrue(admitted[LogLevel.DEBUG.ordinal()][LogLevel.DEBUG.ordinal()]);
        for (boolean a : admitted[LogLevel.DEBUG.ordinal()]) {
            assertTrue(a);
        }
        assertFalse(admitted[LogLevel.INFO.ordinal()][LogLevel.DEBUG.ordinal()]);
        assertTrue(admitted[LogLevel.INFO.ordinal()][LogLevel.INFO.ordinal()]);
        assertTrue(admitted[LogLevel.INFO.ordinal()][LogLevel.WARN.ordinal()]);
        assertTrue(admitted[LogLevel.INFO.ordinal()][LogLevel.ERROR.ordinal()]);
        assertFalse(admitted[LogLevel.WARN.ordinal()][LogLevel.DEBUG.ordinal()]);
        assertFalse(admitted[LogLevel.WARN.ordinal()][LogLevel.INFO.ordinal()]);
        assertTrue(admitted[LogLevel.WARN.ordinal()][LogLevel.WARN.ordinal()]);
        assertTrue(admitted[LogLevel.WARN.ordinal()][LogLevel.ERROR.ordinal()]);
        assertFalse(admitted[LogLevel.ERROR.ordinal()][LogLevel.DEBUG.ordinal()]);
        assertFalse(admitted[LogLevel.ERROR.ordinal()][LogLevel.INFO.ordinal()]);
        assertFalse(admitted[LogLevel.ERROR.ordinal()][LogLevel.WARN.ordinal()]);
        assertTrue(admitted[LogLevel.ERROR.ordinal()][LogLevel.ERROR.ordinal()]);
    }
}
