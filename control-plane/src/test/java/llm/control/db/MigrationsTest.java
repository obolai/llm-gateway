package llm.control.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrationsTest {

    @Test
    void appliesSchemaOnceAndIsIdempotent() {
        Database db = TestPg.database();
        List<String> first = new Migrations(db).run();
        List<String> second = new Migrations(db).run();

        // Every test class shares one TestPg Postgres and class order is
        // unspecified, so another class's @BeforeAll may have applied the
        // schema already. The load-bearing claims hold either way: this call
        // applied at most the whole script set, a re-run applies nothing, and
        // every version is recorded exactly once.
        assertTrue(first.isEmpty() || first.equals(List.of("1", "2")),
                "first run applies every script only when the shared Postgres has not seen them");
        assertEquals(List.of(), second, "re-run must apply nothing");
        assertEquals(List.of("1", "2"), appliedVersions(db));

        db.withConnection(conn -> {
            for (String table : new String[]{"teams", "keys", "usage_events", "admin_audit"}) {
                assertTrue(tableExists(conn, table), table + " should exist after the scripts");
            }
            return null;
        });
    }

    /**
     * The metering shape of the ledger: request_id arrives NOT NULL and
     * UNIQUE (a redelivered event must land as one row, not two), and
     * cost_micros loses its NOT NULL (an unpriced request is recorded with
     * tokens and a NULL cost rather than rejected or invented). Asserted
     * behaviorally — both inserts below fail against the pre-migration
     * column rules — plus the nullability metadata for request_id.
     */
    @Test
    void meteringColumnsLandOnUsageEvents() {
        Database db = TestPg.database();
        new Migrations(db).run();
        String requestId = "metering-migration-test-1";

        db.withConnection(conn -> {
            try {
                assertEquals("NO", nullability(conn, "request_id"),
                        "request_id must be NOT NULL");
                assertEquals("YES", nullability(conn, "cost_micros"),
                        "cost_micros must be nullable");

                // NULL cost accepted: the NOT NULL rule is gone.
                insertUsageRow(conn, requestId);
                // The same request_id twice is one row, not two.
                assertThrows(SQLException.class, () -> insertUsageRow(conn, requestId),
                        "request_id must be UNIQUE");

                try (ResultSet rs = conn.createStatement().executeQuery(
                        "SELECT cost_micros FROM usage_events WHERE request_id = '" + requestId + "'")) {
                    assertTrue(rs.next(), "the unpriced row should be readable");
                    rs.getObject(1);
                    assertTrue(rs.wasNull(), "cost_micros should read back as NULL");
                }
                return null;
            } finally {
                // The shared Postgres outlives this class; a lingering row
                // would leak into every other ledger query.
                conn.createStatement().executeUpdate(
                        "DELETE FROM usage_events WHERE request_id = '" + requestId + "'");
            }
        });
    }

    /** One ledger row with a NULL cost, on a sentinel team nobody queries. */
    private static void insertUsageRow(Connection conn, String requestId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO usage_events(key_id, team_id, logical_model, provider_model, "
                        + "provider, input_tokens, output_tokens, cache_creation_input_tokens, "
                        + "cache_read_input_tokens, cost_micros, price_book_version, latency_ms, "
                        + "status, route_reason, ts, request_id) "
                        + "VALUES (999999, 999999, 'glm-4.6', 'glm-4.6', 'glm', 1, 2, 3, 4, "
                        + "NULL, 'migration-test', 10, 200, 'test', '2020-01-01 00:00:00+00', ?)")) {
            ps.setString(1, requestId);
            ps.executeUpdate();
        }
    }

    private static String nullability(Connection conn, String column) throws SQLException {
        try (ResultSet rs = conn.getMetaData().getColumns(null, "public", "usage_events", column)) {
            assertTrue(rs.next(), column + " column should exist");
            return rs.getString("IS_NULLABLE");
        }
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
