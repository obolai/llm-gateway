package llm.log;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every log line goes through this module — a stray print on the log stream
 * would break the one-JSON-object-per-line contract. The only sanctioned raw
 * reference is the stderr sink itself. Comments count too: if a comment needs
 * to mention a print, the code is probably doing the wrong thing.
 */
class NoRawPrintTest {

    private static final Path MAIN_SOURCES = Path.of("src/main/java");

    private static final Pattern RAW_PRINT = Pattern.compile(
            "System\\.(out|err|console|getLogger)|printStackTrace|java\\.util\\.logging"
                    + "|FileDescriptor\\.(out|err)|import static java\\.lang\\.System\\.\\*");

    private static final Map<String, Integer> EXPECTED = Map.of("llm/log/Log.java System.err", 1);

    @Test
    void noRawPrintsOutsideTheSanctionedSink() throws IOException {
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
