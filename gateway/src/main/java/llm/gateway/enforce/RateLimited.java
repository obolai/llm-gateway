package llm.gateway.enforce;

/**
 * Refused for request rate: the key may try again after this many
 * milliseconds, when its oldest in-flight request leaves the window.
 */
public record RateLimited(long retryAfterMs) implements EnforcementResult {
}
