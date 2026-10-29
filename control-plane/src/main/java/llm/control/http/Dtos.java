package llm.control.http;

import java.util.List;
import java.util.Map;

/** Admin API wire records. Key hashes never appear here (D11). */
public final class Dtos {

    public record CreateKeyRequest(String team, List<String> models, long dailyBudgetCents, int rpmLimit) {
    }

    public record CreatedKey(long keyId, String key) {
    }

    public record KeyView(long keyId, String team, List<String> models,
                          long dailyBudgetCents, int rpmLimit, boolean revoked, String createdAt) {
    }

    public record TeamRequest(String name, long monthlyBudgetCents) {
    }

    public record TeamView(long teamId, String name, long monthlyBudgetCents) {
    }

    /** Raw usage_events rows (column name → value), serialized as JSON objects with ISO instants. */
    public record UsageView(List<Map<String, Object>> events) {
    }

    private Dtos() {
    }
}
