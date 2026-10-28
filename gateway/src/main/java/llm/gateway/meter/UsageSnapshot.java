package llm.gateway.meter;

public record UsageSnapshot(long inputTokens, long outputTokens, long cacheCreationTokens,
                            long cacheReadTokens) {

    public static final UsageSnapshot ZERO = new UsageSnapshot(0, 0, 0, 0);
}
