package llm.contract;

import java.time.Instant;

/** One metered provider call. The ledger row (phase 6) mirrors these fields. */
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
        Instant ts) {
}
