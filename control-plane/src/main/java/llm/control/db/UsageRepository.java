package llm.control.db;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read side of the usage ledger: raw usage_events rows as column-name → value
 * maps (JSON-ready, ttft_ms null when no byte ever arrived). Written only by
 * the phase-6 metering consumer (D10); until then every query is a real
 * SELECT over an empty table, never a fabricated answer.
 */
public final class UsageRepository {

    private static final int LIMIT = 200;

    // Every column is e.-qualified: the team filter joins teams, whose id
    // would otherwise make the bare names ambiguous.
    private static final String COLUMNS = "e.id, e.key_id, e.team_id, e.session_id, e.logical_model, "
            + "e.provider_model, e.provider, e.input_tokens, e.output_tokens, e.cache_creation_input_tokens, "
            + "e.cache_read_input_tokens, e.cost_micros, e.price_book_version, e.ttft_ms, e.latency_ms, "
            + "e.status, e.route_reason, e.ts";

    private final Database db;

    public UsageRepository(Database db) {
        this.db = db;
    }

    /**
     * Most recent ledger rows, newest first. Filters are optional and composed
     * with bind parameters only: {@code team} is an exact team name (joined),
     * {@code day} an ISO yyyy-MM-dd selecting that UTC day [00:00, next 00:00).
     *
     * @throws IllegalArgumentException when day is present but not an ISO date
     */
    public List<Map<String, Object>> recent(String team, String day) {
        LocalDate date = parseDay(day);
        return db.withConnection(conn -> {
            List<String> clauses = new ArrayList<>();
            if (team != null && !team.isBlank()) {
                clauses.add("t.name = ?");
            }
            if (date != null) {
                clauses.add("e.ts >= ?");
                clauses.add("e.ts < ?");
            }
            String sql = "SELECT " + COLUMNS + " FROM usage_events e"
                    + (team != null && !team.isBlank() ? " JOIN teams t ON t.id = e.team_id" : "")
                    + (clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses))
                    + " ORDER BY e.ts DESC LIMIT " + LIMIT;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int index = 1;
                if (team != null && !team.isBlank()) {
                    ps.setString(index++, team.trim());
                }
                if (date != null) {
                    ps.setTimestamp(index++, Timestamp.from(date.atStartOfDay(ZoneOffset.UTC).toInstant()));
                    ps.setTimestamp(index++, Timestamp.from(date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> rows = new ArrayList<>();
                    while (rs.next()) {
                        rows.add(row(rs));
                    }
                    return List.copyOf(rows);
                }
            }
        });
    }

    private static LocalDate parseDay(String day) {
        if (day == null || day.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(day);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("day must be an ISO date (yyyy-MM-dd): " + day);
        }
    }

    /** Column order preserved; timestamps as Instant so the mapper writes ISO-8601. */
    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("key_id", rs.getLong("key_id"));
        row.put("team_id", rs.getLong("team_id"));
        row.put("session_id", rs.getString("session_id"));
        row.put("logical_model", rs.getString("logical_model"));
        row.put("provider_model", rs.getString("provider_model"));
        row.put("provider", rs.getString("provider"));
        row.put("input_tokens", rs.getLong("input_tokens"));
        row.put("output_tokens", rs.getLong("output_tokens"));
        row.put("cache_creation_input_tokens", rs.getLong("cache_creation_input_tokens"));
        row.put("cache_read_input_tokens", rs.getLong("cache_read_input_tokens"));
        row.put("cost_micros", rs.getLong("cost_micros"));
        row.put("price_book_version", rs.getString("price_book_version"));
        // BIGINT NULL stays null — the gateway's -1 sentinel maps to NULL on insert.
        row.put("ttft_ms", rs.getObject("ttft_ms"));
        row.put("latency_ms", rs.getLong("latency_ms"));
        row.put("status", rs.getInt("status"));
        row.put("route_reason", rs.getString("route_reason"));
        row.put("ts", rs.getTimestamp("ts").toInstant());
        return row;
    }
}
