package llm.gateway.proxy;

import java.util.Map;
import java.util.Optional;

/**
 * The routable provider set: one config per provider name, containing only
 * providers whose API key is configured. A provider absent here is never
 * routed to — a visible route refusal, never a silent fallback.
 */
public record Providers(Map<String, ProviderConfig> byName) {

    public Providers {
        byName = Map.copyOf(byName);
    }

    public Optional<ProviderConfig> find(String name) {
        return Optional.ofNullable(byName.get(name));
    }
}
