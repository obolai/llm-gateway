package llm.contract;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable fleet registry: models keyed by lowercase id, per-provider
 * capability lists, the price table, and the per-provider HTTP-429 markers
 * that identify quota exhaustion. Parsed once at startup and never mutated;
 * changes ship as a new registry file and a rollout.
 */
public record ModelRegistry(String version, Map<String, ModelEntry> models,
                            Map<String, List<String>> capabilities,
                            Map<String, PriceEntry> prices,
                            Map<String, List<String>> quotaMarkers) {

    /** Lookup by the model name exactly as the client sent it — clients send
     * the same model in either case, and both spellings are the same model. */
    public Optional<ModelEntry> resolve(String requestedModel) {
        if (requestedModel == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(models.get(requestedModel.toLowerCase(Locale.ROOT)));
    }
}
