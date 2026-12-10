package llm.contract;

import llm.test.SourceScan;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The contracts are shared by everything that reads them, the logger
 * included, so they print nothing at all — no stream, no logger, no file
 * descriptor. There is no sanctioned writer in this module. Comments count
 * too: if a comment needs to mention a print, the code is probably doing the
 * wrong thing.
 */
class NoRawPrintTest {

    /** Nothing under the contracts may print raw. */
    private static final Map<String, Integer> EXPECTED = Map.of();

    @Test
    void nothingPrintsFromTheContracts() throws IOException {
        Map<String, Integer> actual = SourceScan.rawPrints();
        assertEquals(EXPECTED, actual,
                () -> "raw print tokens under src/main/java (comments count): " + actual);
    }
}
