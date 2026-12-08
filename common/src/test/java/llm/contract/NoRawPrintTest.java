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
 * The contracts are shared by everything that reads them, the logger
 * included, so they print nothing at all — no stream, no logger, no file
 * descriptor. There is no sanctioned writer in this module. Comments count
 * too: if a comment needs to mention a print, the code is probably doing the
 * wrong thing.
 */
class NoRawPrintTest {

    private static final Path MAIN_SOURCES = Path.of("src/main/java");

    private static final Pattern RAW_PRINT = Pattern.compile(
            "System\\.(out|err|console|getLogger)|printStackTrace|java\\.util\\.logging"
                    + "|FileDescriptor\\.(out|err)|import static java\\.lang\\.System\\.\\*");

    /** Nothing under the contracts may print raw. */
    private static final Map<String, Integer> EXPECTED = Map.of();

    @Test
    void nothingPrintsFromTheContracts() throws IOException {
        Map<String, Integer> actual = new LinkedHashMap<>();
        List<Path> sources;
        try (Stream<Path> walk = Files.walk(MAIN_SOURCES)) {
            sources = walk.filter(path -> path.toString().endsWith(".java")).sorted().toList();
        }
        for (Path source : sources) {
            scan(source, actual);
        }
        assertEquals(EXPECTED, actual,
                () -> "raw print tokens under src/main/java (comments count): " + actual);
    }

    private static void scan(Path source, Map<String, Integer> actual) throws IOException {
        Matcher matcher = RAW_PRINT.matcher(Files.readString(source));
        while (matcher.find()) {
            String key = MAIN_SOURCES.relativize(source).toString().replace('\\', '/') + " " + matcher.group();
            actual.merge(key, 1, Integer::sum);
        }
    }
}
