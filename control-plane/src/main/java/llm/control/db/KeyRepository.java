package llm.control.db;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class KeyRepository {

    private final Database db;

    public KeyRepository(Database db) {
        this.db = db;
    }

    public long insert(String keyHash, long teamId, String allowlist, long dailyBudgetCents, int rpmLimit) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO keys(key_hash, team_id, model_allowlist, daily_budget_cents, rpm_limit) "
                            + "VALUES (?, ?, ?, ?, ?) RETURNING id")) {
                ps.setString(1, keyHash);
                ps.setLong(2, teamId);
                ps.setString(3, allowlist);
                ps.setLong(4, dailyBudgetCents);
                ps.setInt(5, rpmLimit);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    public Optional<KeyRow> findByHash(String keyHash) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, key_hash, team_id, model_allowlist, daily_budget_cents, rpm_limit, "
                            + "revoked_at, created_at FROM keys WHERE key_hash = ?")) {
                ps.setString(1, keyHash);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(rowToKey(rs)) : Optional.empty();
                }
            }
        });
    }

    public List<KeyRow> list() {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, key_hash, team_id, model_allowlist, daily_budget_cents, rpm_limit, "
                            + "revoked_at, created_at FROM keys ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                List<KeyRow> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rowToKey(rs));
                }
                return out;
            }
        });
    }

    public boolean revoke(long id) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE keys SET revoked_at = now() WHERE id = ? AND revoked_at IS NULL")) {
                ps.setLong(1, id);
                return ps.executeUpdate() == 1;
            }
        });
    }

    private static KeyRow rowToKey(ResultSet rs) throws SQLException {
        Timestamp revoked = rs.getTimestamp("revoked_at");
        return new KeyRow(rs.getLong("id"), rs.getString("key_hash"), rs.getLong("team_id"),
                rs.getString("model_allowlist"), rs.getLong("daily_budget_cents"), rs.getInt("rpm_limit"),
                revoked == null ? Optional.empty() : Optional.of(revoked.toInstant()),
                rs.getTimestamp("created_at").toInstant());
    }
}
