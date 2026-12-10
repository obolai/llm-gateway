package llm.test;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A decision identifier is a pointer into a document that amends and moves;
 * the code is the thing that stays. A comment naming one sends its reader on a
 * hunt the comment should have spared them, so the gate holds on tests too.
 */
class NoDecisionIdTest {

    private static final Map<String, Integer> EXPECTED = Map.of();

    @Test
    void noSourceNamesADecisionIdentifier() throws IOException {
        Map<String, Integer> actual = SourceScan.decisionIds();
        assertEquals(EXPECTED, actual,
                () -> "decision identifiers in shipped or test sources: " + actual);
    }
}
