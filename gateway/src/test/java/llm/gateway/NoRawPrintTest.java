package llm.gateway;

import llm.test.SourceScan;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every service log line goes through the logging module, one JSON object per
 * line on stderr. A stray print would sit outside that contract — unreadable
 * by whatever collects the lines, and unchecked for what a line may carry.
 * The gateway has no sanctioned raw writer: usage events ride the Redis
 * stream the ledger consumes, not stdout. Comments count too: if a comment
 * needs to mention a print, the code is probably doing the wrong thing.
 */
class NoRawPrintTest {

    private static final Map<String, Integer> EXPECTED = Map.of();

    @Test
    void noRawPrintsAnywhereInShippedSources() throws IOException {
        Map<String, Integer> actual = SourceScan.rawPrints();
        assertEquals(EXPECTED, actual,
                () -> "raw print tokens under src/main/java (comments count): " + actual);
    }
}
