package llm.gateway.enforce;

/**
 * The request is admitted. Totals are what the counters hold after this
 * request's estimate was reserved; limits are the caps those totals count
 * against, 0 for a tier that is unlimited. A tier that was never asked
 * (limit 0) reports a 0 total, so the pairs are only meaningful where a
 * cap exists — they exist so a caller can judge utilization without a
 * second Redis roundtrip.
 */
public record Allowed(long keyTotalMicros, long keyLimitMicros,
                      long teamTotalMicros, long teamLimitMicros) implements EnforcementResult {
}
