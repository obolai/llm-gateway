package llm.log;

import llm.test.SourceScan;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every log line goes through this module — a stray print on the log stream
 * would break the one-JSON-object-per-line contract. The only sanctioned raw
 * reference is the stderr sink itself. Comments count too: if a comment needs
 * to mention a print, the code is probably doing the wrong thing.
 */
class NoRawPrintTest {

    private static final Map<String, Integer> EXPECTED = Map.of("llm/log/Log.java System.err", 1);

    @Test
    void noRawPrintsOutsideTheSanctionedSink() throws IOException {
        Map<String, Integer> actual = SourceScan.rawPrints();
        assertEquals(EXPECTED, actual,
                () -> "raw print tokens under src/main/java (comments count): " + actual);
    }
}
