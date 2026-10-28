package llm.control.db;

import java.sql.PreparedStatement;

public final class AuditRepository {

    private final Database db;

    public AuditRepository(Database db) {
        this.db = db;
    }

    public void append(String actor, String action, String entity, String detailJson) {
        db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO admin_audit(actor, action, entity, detail_json) VALUES (?, ?, ?, ?)")) {
                ps.setString(1, actor);
                ps.setString(2, action);
                ps.setString(3, entity);
                ps.setString(4, detailJson);
                ps.executeUpdate();
                return null;
            }
        });
    }
}
