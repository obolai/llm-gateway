package llm.contract;

import java.util.List;

/**
 * Authorization + attribution for one virtual key. Sole source: Postgres
 * `keys` table joined with `teams` (spec D4); the gateway holds instances in
 * a 60s in-process cache. `modelAllowlist` carries logical model names;
 * the single entry "*" means unrestricted.
 */
public record KeyPolicy(
        long keyId,
        long teamId,
        String teamName,
        List<String> modelAllowlist,
        long dailyBudgetCents,
        int rpmLimit,
        boolean revoked) {
}
