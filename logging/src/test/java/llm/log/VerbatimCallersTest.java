package llm.log;

import llm.test.SourceScan;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The module that defines {@link Verbatim} constructs it nowhere itself: the
 * wrapper exists for a caller with a sanctioned bound, and this module's
 * shipped sources own no such bound (the renderer only unwraps). Comments
 * count, as in every source gate.
 */
class VerbatimCallersTest {

    @Test
    void verbatimIsNeverConstructedInsideTheLoggingModule() throws IOException {
        Map<String, Integer> actual = SourceScan.tokenInMainSources("new Verbatim(");
        assertEquals(Map.of(), actual,
                () -> "new Verbatim( under src/main/java (comments count): " + actual);
    }
}
