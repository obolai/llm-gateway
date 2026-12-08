package llm.control;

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
 * Every service log line goes through the logging module, one JSON object per
 * line on stderr. A stray print would sit outside that contract — unreadable
 * by whatever collects the lines, and unchecked for what a line may carry.
 * The one sanctioned raw writer is the llm CLI's output: its stdout and
 * stderr are the operator's interface, not a log. Comments count too: if a
 * comment needs to mention a print, the code is probably doing the wrong
 * thing.
 */
class NoRawPrintTest {

    private static final Path MAIN_SOURCES = Path.of("src/main/java");

    private static final Pattern RAW_PRINT = Pattern.compile(
            "System\\.(out|err|console|getLogger)|printStackTrace|java\\.util\\.logging"
                    + "|FileDescriptor\\.(out|err)|import static java\\.lang\\.System\\.\\*");

    private static final Map<String, Integer> EXPECTED = Map.of(
            "llm/control/LlmCli.java System.err", 1,
            "llm/control/LlmCli.java System.out", 1);

    @Test
    void noRawPrintsOutsideTheCli() throws IOException {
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
