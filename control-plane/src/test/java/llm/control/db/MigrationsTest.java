package llm.control.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrationsTest {

    @Test
    void appliesSchemaOnceAndIsIdempotent() {
        Database db = TestPg.database();
        List<String> first = new Migrations(db).run();
        List<String> second = new Migrations(db).run();

        // Every test class shares one TestPg Postgres and class order is
        // unspecified, so another class's @BeforeAll may have applied V1
        // already. The load-bearing claims hold either way: this call applied
        // at most V1, a re-run applies nothing, and V1 is recorded exactly once.
        assertTrue(first.isEmpty() || first.equals(List.of("1")),
                "first run applies V1 only when the shared Postgres has not seen it");
        assertEquals(List.of(), second, "re-run must apply nothing");
        assertEquals(List.of("1"), appliedVersions(db));

        db.withConnection(conn -> {
            for (String table : new String[]{"teams", "keys", "usage_events", "admin_audit"}) {
                assertTrue(tableExists(conn, table), table + " should exist after V1");
            }
            return null;
        });
    }

    private static List<String> appliedVersions(Database db) {
        return db.withConnection(conn -> {
            try (ResultSet rs = conn.createStatement().executeQuery(
                    "SELECT version FROM schema_migrations ORDER BY version")) {
                List<String> versions = new java.util.ArrayList<>();
                while (rs.next()) {
                    versions.add(rs.getString(1));
                }
                return versions;
            }
        });
    }

    /**
     * AdminMain runs from the installDist jar in the container, so scripts()
     * must find db/migration inside jar classpath entries, not just exploded
     * directories. Builds a one-entry jar and enumerates through a loader
     * whose only classpath is that jar.
     */
    @Test
    void enumeratesMigrationsFromJarClasspath(@TempDir Path temp) throws Exception {
        Path jar = temp.resolve("migrations.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            // Directory entries are what Gradle's jar task emits; the classpath
            // machinery needs them to report db/migration as a resource root.
            out.putNextEntry(new JarEntry("db/migration/"));
            out.closeEntry();
            out.putNextEntry(new JarEntry("db/migration/V1__init.sql"));
            out.write(Files.readAllBytes(Paths.get(
                    MigrationsTest.class.getResource("/db/migration/V1__init.sql").toURI())));
            out.closeEntry();
        }

        try (URLClassLoader jarOnly = new URLClassLoader(new URL[]{jar.toUri().toURL()}, null)) {
            List<Migrations.Script> scripts = Migrations.scripts(jarOnly);
            assertEquals(1, scripts.size());
            assertEquals("V1__init.sql", scripts.get(0).file());
            assertEquals("1", scripts.get(0).version());
            assertTrue(scripts.get(0).sql().contains("CREATE TABLE teams"),
                    "script body should be read from inside the jar");
        }
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (ResultSet rs = conn.getMetaData().getTables(null, "public", table, new String[]{"TABLE"})) {
            return rs.next();
        }
    }
}
