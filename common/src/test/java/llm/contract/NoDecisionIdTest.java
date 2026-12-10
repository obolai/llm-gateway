package llm.contract;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A decision identifier is a pointer into a document that amends and moves;
 * the code is the thing that stays. A comment naming one sends its reader on a
 * hunt the comment should have spared them, so the gate holds on tests too.
 */
class NoDecisionIdTest {

    private static final List<Path> SOURCES = List.of(Path.of("src/main/java"), Path.of("src/test/java"));

    private static final Pattern IDENTIFIER = Pattern.compile(
            "\\bD(?:[1-9]|1[0-3])\\b"
                    + "|\\bP\\d+-\\d+\\b"
                    + "|docs/(?:specs|plans)/"
                    + "|\\bruling \\d+");

    private static final Map<String, Integer> EXPECTED = Map.of();

    @Test
    void noSourceNamesADecisionIdentifier() throws IOException {
        Map<String, Integer> actual = new LinkedHashMap<>();
        for (Path root : SOURCES) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            List<Path> sources;
            try (Stream<Path> walk = Files.walk(root)) {
                sources = walk.filter(path -> path.toString().endsWith(".java")).sorted().toList();
            }
            for (Path source : sources) {
                scan(source, actual);
            }
        }
        assertEquals(EXPECTED, actual,
                () -> "decision identifiers in shipped or test sources: " + actual);
    }

    private static void scan(Path source, Map<String, Integer> actual) throws IOException {
        Matcher matcher = IDENTIFIER.matcher(Files.readString(source));
        while (matcher.find()) {
            String key = source.toString().replace('\\', '/') + " " + matcher.group();
            actual.merge(key, 1, Integer::sum);
        }
    }
}
