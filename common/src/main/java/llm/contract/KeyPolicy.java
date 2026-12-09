package llm.contract;

import java.util.List;

/**
 * Authorization + attribution for one virtual key. Sole source: Postgres
 * `keys` table joined with `teams` (spec D4); the gateway holds instances in
 * a 60s in-process cache. `modelAllowlist` carries logical model names;
 * the single entry "*" means unrestricted. Both budgets are USD cents and
 * 0 means unlimited: `dailyBudgetCents` caps the key's own spend per UTC
 * day, `monthlyBudgetCents` the spend of its whole team per UTC month.
 */
public record KeyPolicy(
        long keyId,
        long teamId,
        String teamName,
        List<String> modelAllowlist,
        long dailyBudgetCents,
        int rpmLimit,
        long monthlyBudgetCents,
        boolean revoked) {
}
