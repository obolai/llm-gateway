package llm.gateway.enforce;

/**
 * The verdict of an admission-time enforcement check: the request is either
 * admitted — carrying the spend it just reserved — or refused for exactly
 * one reason, which the caller maps onto a client-facing status.
 */
public sealed interface EnforcementResult permits Allowed, RateLimited,
        BudgetExceeded, EnforcementUnavailable {
}
