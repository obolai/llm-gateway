package llm.control.db;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrationsTest {

    @Test
    void appliesSchemaOnceAndIsIdempotent() {
        Database db = TestPg.database();
        List<String> first = new Migrations(db).run();
        List<String> second = new Migrations(db).run();

        assertEquals(List.of("1"), first);
        assertEquals(List.of(), second, "re-run must apply nothing");

        db.withConnection(conn -> {
            for (String table : new String[]{"teams", "keys", "usage_events", "admin_audit"}) {
                assertTrue(tableExists(conn, table), table + " should exist after V1");
            }
            return null;
        });
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (ResultSet rs = conn.getMetaData().getTables(null, "public", table, new String[]{"TABLE"})) {
            return rs.next();
        }
    }
}
