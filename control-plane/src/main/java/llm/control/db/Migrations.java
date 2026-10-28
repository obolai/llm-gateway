package llm.control.db;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Flyway-style ordering without the framework: applies classpath
 * db/migration/V&lt;n&gt;__*.sql in filename order, once each, tracked in
 * schema_migrations. Each file runs in its own transaction.
 */
public final class Migrations {

    private static final String MIGRATION_DIR = "db/migration";

    /** One classpath script: file name, version id ("1" for V1__init.sql), and its SQL. */
    private record Script(String file, String version, String sql) {
    }

    private final Database database;

    public Migrations(Database database) {
        this.database = database;
    }

    /** @return version ids applied by this call; empty when everything was already applied */
    public List<String> run() {
        List<Script> scripts = scripts();
        List<String> applied = new ArrayList<>();
        database.withConnection(conn -> {
            ensureTrackingTable(conn);
            for (Script script : scripts) {
                if (alreadyApplied(conn, script.version())) {
                    continue;
                }
                apply(conn, script);
                applied.add(script.version());
            }
            return null;
        });
        return List.copyOf(applied);
    }

    /**
     * Every V*.sql under every db/migration classpath root, keyed by file name
     * so TreeMap's natural order gives us filename order.
     */
    private static List<Script> scripts() {
        TreeMap<String, Path> files = new TreeMap<>();
        try {
            Enumeration<URL> roots = Migrations.class.getClassLoader().getResources(MIGRATION_DIR);
            while (roots.hasMoreElements()) {
                Path dir = Paths.get(roots.nextElement().toURI());
                try (var listing = Files.list(dir)) {
                    for (Path file : (Iterable<Path>) listing::iterator) {
                        String name = file.getFileName().toString();
                        if (name.startsWith("V") && name.endsWith(".sql")) {
                            files.put(name, file);
                        }
                    }
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("cannot enumerate migrations", e);
        }
        try {
            List<Script> scripts = new ArrayList<>(files.size());
            for (Map.Entry<String, Path> entry : files.entrySet()) {
                String name = entry.getKey();
                String sql = Files.readString(entry.getValue(), StandardCharsets.UTF_8);
                scripts.add(new Script(name, name.substring(1, name.indexOf("__")), sql));
            }
            return List.copyOf(scripts);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read migrations", e);
        }
    }

    /** Applies one script plus its tracking row atomically; rolls back both on failure. */
    private static void apply(Connection conn, Script script) throws SQLException {
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.execute(script.sql());
            try (PreparedStatement ins = conn.prepareStatement(
                    "INSERT INTO schema_migrations(version) VALUES (?)")) {
                ins.setString(1, script.version());
                ins.executeUpdate();
            }
            conn.commit();
        } catch (Exception e) {
            conn.rollback();
            throw new SQLException("migration " + script.file() + " failed: " + e.getMessage(), e);
        } finally {
            conn.setAutoCommit(true);
        }
    }

    private static void ensureTrackingTable(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_migrations("
                    + "version TEXT PRIMARY KEY, applied_at TIMESTAMPTZ NOT NULL DEFAULT now())");
        }
    }

    private static boolean alreadyApplied(Connection conn, String version) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM schema_migrations WHERE version = ?")) {
            ps.setString(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
