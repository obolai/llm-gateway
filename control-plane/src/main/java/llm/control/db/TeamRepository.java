package llm.control.db;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class TeamRepository {

    private final Database db;

    public TeamRepository(Database db) {
        this.db = db;
    }

    public long create(String name, long monthlyBudgetCents) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO teams(name, monthly_budget_cents) VALUES (?, ?) RETURNING id")) {
                ps.setString(1, name);
                ps.setLong(2, monthlyBudgetCents);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    public Optional<Team> findByName(String name) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, name, monthly_budget_cents FROM teams WHERE name = ?")) {
                ps.setString(1, name);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(rowToTeam(rs)) : Optional.empty();
                }
            }
        });
    }

    public List<Team> list() {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, name, monthly_budget_cents FROM teams ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                List<Team> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rowToTeam(rs));
                }
                return out;
            }
        });
    }

    private static Team rowToTeam(ResultSet rs) throws SQLException {
        return new Team(rs.getLong("id"), rs.getString("name"), rs.getLong("monthly_budget_cents"));
    }
}
