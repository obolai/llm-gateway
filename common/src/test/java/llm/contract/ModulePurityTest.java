package llm.contract;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * common/ holds data contracts only — records and JSON codecs, no logic, no
 * I/O. If it ever grew a dependency on another module, the contracts would
 * stop being shareable by everything that reads them.
 */
class ModulePurityTest {

    /** Any import of the logger, plain or static. */
    private static final Pattern LOGGER_IMPORT = Pattern.compile("import\\s+(static\\s+)?llm\\.log\\.");

    @Test
    void commonDeclaresNoModuleDependencies() throws IOException {
        String buildScript = Files.readString(Path.of("build.gradle.kts"));
        assertFalse(buildScript.contains("project("),
                () -> "common/build.gradle.kts must stay contracts-only:\n" + buildScript);
    }

    @Test
    void commonImportsNothingFromTheLogger() throws IOException {
        // The services read the contracts through the logger's own clients;
        // an import of the logger here would turn that relationship around.
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(Path.of("src/main/java"))) {
            for (Path source : walk.filter(path -> path.toString().endsWith(".java")).toList()) {
                if (LOGGER_IMPORT.matcher(Files.readString(source)).find()) {
                    offenders.add(source.toString());
                }
            }
        }
        assertTrue(offenders.isEmpty(), () -> "common/src/main imports the logger: " + offenders);
    }
}
