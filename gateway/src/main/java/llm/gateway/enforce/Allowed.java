package llm.gateway.enforce;

import java.time.Instant;

/**
 * The request is admitted. A capped tier's total is what its cap was judged
 * against — the counter read floored at zero, plus this request's estimate —
 * which is not what the counter stores when an earlier build drove it negative.
 *
 * <p>The limit fields are the caps those totals were judged against, 0 for a
 * tier that is unlimited — which was never asked, reserved nothing, and
 * reports a 0 total the estimate must not be added to.
 *
 * <p>{@code reservedAt} is the instant the check stamped: the correction that
 * follows must book against the counters this reservation went to.
 */
public record Allowed(long keyTotalMicros, long keyLimitMicros,
                      long teamTotalMicros, long teamLimitMicros,
                      Instant reservedAt) implements EnforcementResult {
}
