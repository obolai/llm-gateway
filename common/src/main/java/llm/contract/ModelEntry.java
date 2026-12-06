package llm.contract;

/**
 * One routable model: the registry id clients ask for, the provider that
 * serves it, the provider's own model id, and the registry id to fail over to
 * (null when the model has no failover pair).
 */
public record ModelEntry(String id, String provider, String modelId, String failover) {
}
