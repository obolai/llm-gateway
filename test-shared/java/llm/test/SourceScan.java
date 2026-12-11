package llm.test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scan behind both source gates: raw prints and decision identifiers.
 * Each module compiles this class into its own tests and runs it against its
 * own working directory, so a rule is stated here once and every module
 * enforces it. A rule held per module would drift, and a drifted gate passes.
 */
public final class SourceScan {

    private static final Path MAIN_SOURCES = Path.of("src/main/java");

    private static final Pattern RAW_PRINT = Pattern.compile(
            "System\\.(out|err|console|getLogger)|printStackTrace|java\\.util\\.logging"
                    + "|FileDescriptor\\.(out|err)|import static java\\.lang\\.System\\.\\*");

    private static final Pattern DECISION_ID = Pattern.compile(
            "\\bD(?:[1-9]|1[0-3])\\b"
                    + "|\\bP\\d+-\\d+\\b"
                    + "|docs/(?:specs|plans)/"
                    + "|\\bruling \\d+");

    private SourceScan() {
    }

    /** Raw print tokens under shipped sources, keyed "path token" — comments count. */
    public static Map<String, Integer> rawPrints() throws IOException {
        return scan(List.of(MAIN_SOURCES), RAW_PRINT);
    }

    /** Decision identifiers under shipped and test sources, keyed "path token". */
    public static Map<String, Integer> decisionIds() throws IOException {
        return scan(List.of(MAIN_SOURCES, Path.of("src/test/java")), DECISION_ID);
    }

    /** Occurrences of a literal token under shipped sources, keyed "path token" — comments count. */
    public static Map<String, Integer> tokenInMainSources(String token) throws IOException {
        return scan(List.of(MAIN_SOURCES), Pattern.compile(Pattern.quote(token)));
    }

    private static Map<String, Integer> scan(List<Path> roots, Pattern pattern) throws IOException {
        Map<String, Integer> hits = new LinkedHashMap<>();
        int scanned = 0;
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            List<Path> sources;
            try (Stream<Path> walk = Files.walk(root)) {
                sources = walk.filter(path -> path.toString().endsWith(".java")).sorted().toList();
            }
            for (Path source : sources) {
                scanned++;
                collect(source, root.relativize(source).toString().replace('\\', '/'), pattern, hits);
            }
        }
        // Without this, a wrong working directory scans nothing and an empty
        // expectation matches an empty result — a gate that proves nothing.
        assertTrue(scanned > 0, "no sources scanned: the working directory is not a module root");
        return hits;
    }

    private static void collect(Path source, String name, Pattern pattern, Map<String, Integer> hits)
            throws IOException {
        Matcher matcher = pattern.matcher(Files.readString(source));
        while (matcher.find()) {
            hits.merge(name + " " + matcher.group(), 1, Integer::sum);
        }
    }
}
