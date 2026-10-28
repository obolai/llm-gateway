package llm.control.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * Connection source. Per-operation connections — phase-2 volume is rare admin
 * writes plus one gateway cache-miss read per key per minute; a pool would be
 * machinery with no work to do (spec D3, no frameworks).
 */
public record Database(String url, String user, String password) {

    @FunctionalInterface
    public interface SqlFn<T, R> {
        R apply(T t) throws SQLException;
    }

    public Connection open() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    public <T> T withConnection(SqlFn<Connection, T> fn) {
        try (Connection conn = open()) {
            return fn.apply(conn);
        } catch (SQLException e) {
            throw new UncheckedSQLException("database operation failed: " + e.getMessage(), e);
        }
    }
}
