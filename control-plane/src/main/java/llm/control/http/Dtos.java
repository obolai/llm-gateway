package llm.control.http;

import java.util.List;
import java.util.Map;

/** Admin API wire records. Key hashes never appear here. */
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

    /**
     * Ledger response: raw usage_events rows (column name → value, ISO
     * instants) plus the totals over the same filtered window — priced_rows,
     * unpriced_rows, cost_micros_sum, snake_case like the row column names.
     */
    public record UsageView(List<Map<String, Object>> rows, Map<String, Object> totals) {
    }

    private Dtos() {
    }
}
