package llm.gateway.enforce;

/**
 * Refused because a budget cap is exhausted. {@code which} is "daily" for
 * the key's own UTC-day cap, "team-monthly" for its team's UTC-month cap;
 * {@code limitMicros} carries the exhausted cap so a caller can name the
 * dollar figure. Nothing was consumed: the deny path reserves no spend.
 */
public record BudgetExceeded(String which, long limitMicros) implements EnforcementResult {
}
