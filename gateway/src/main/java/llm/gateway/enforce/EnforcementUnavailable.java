package llm.gateway.enforce;

/**
 * Refused because a budget counter could not be consulted. Admitting spend
 * that cannot be checked could silently blow a cap, so budget enforcement
 * fails closed — while rate limiting fails open (an unreachable rate
 * limiter degrades to unlimited rather than blocking every request).
 * {@code cause} is a stable operator-facing phrase, never raw Redis output.
 */
public record EnforcementUnavailable(String cause) implements EnforcementResult {
}
