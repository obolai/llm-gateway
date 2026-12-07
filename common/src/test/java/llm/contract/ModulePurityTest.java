package llm.contract;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * common/ holds data contracts only — records and JSON codecs, no logic, no
 * I/O. If it ever grew a dependency on another module, the contracts would
 * stop being shareable by everything that reads them.
 */
class ModulePurityTest {

    @Test
    void commonDeclaresNoModuleDependencies() throws IOException {
        String buildScript = Files.readString(Path.of("build.gradle.kts"));
        assertFalse(buildScript.contains("project("),
                () -> "common/build.gradle.kts must stay contracts-only:\n" + buildScript);
    }
}
