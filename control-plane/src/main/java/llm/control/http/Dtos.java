package llm.control.http;

import java.util.List;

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

    public record UsageView(List<String> events) {
    }

    private Dtos() {
    }
}
