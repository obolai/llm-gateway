package llm.control;

import llm.test.SourceScan;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every service log line goes through the logging module, one JSON object per
 * line on stderr. A stray print would sit outside that contract — unreadable
 * by whatever collects the lines, and unchecked for what a line may carry.
 * The one sanctioned raw writer is the llm CLI's output: its stdout and
 * stderr are the operator's interface, not a log. Comments count too: if a
 * comment needs to mention a print, the code is probably doing the wrong
 * thing.
 */
class NoRawPrintTest {

    private static final Map<String, Integer> EXPECTED = Map.of(
            "llm/control/LlmCli.java System.err", 1,
            "llm/control/LlmCli.java System.out", 1);

    @Test
    void noRawPrintsOutsideTheCli() throws IOException {
        Map<String, Integer> actual = SourceScan.rawPrints();
        assertEquals(EXPECTED, actual,
                () -> "raw print tokens under src/main/java (comments count): " + actual);
    }
}
