package llm.contract;

import java.time.Instant;

/**
 * One metered provider call. The ledger row (phase 6) mirrors these fields.
 * {@code requestId} is the gateway's own id for the request, the same one on
 * its log line — the two streams are joined on it. {@code teamId} attributes
 * the call to the key's team, and {@code priceBookVersion} names the price
 * book that priced it. {@code costMicros} is null when the request could not
 * be priced — the tokens stand on their own, and no number is invented.
 */
public record UsageEvent(
        String keyId,
        String sessionId,
        String logicalModel,
        String providerModel,
        String provider,
        long inputTokens,
        long outputTokens,
        long cacheCreationTokens,
        long cacheReadTokens,
        long ttftMs,
        long latencyMs,
        int status,
        String routeReason,
        Instant ts,
        long teamId,
        Long costMicros,
        String priceBookVersion,
        String requestId) {
}
