package llm.gateway.route;

import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.Providers;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns a requested model into an ordered hop list of at most two attempts:
 * the registry home, plus its failover pair when that provider is configured.
 * A home with an open circuit (or no key) promotes the failover pair to the
 * only attempt — waiting in front of a provider we believe is down just adds
 * its outage to the user's latency.
 */
public final class RoutePlanner {

    private final ModelRegistry registry;
    private final Providers providers;
    private final Breakers breakers;

    public RoutePlanner(ModelRegistry registry, Providers providers, Breakers breakers) {
        this.registry = registry;
        this.providers = providers;
        this.breakers = breakers;
    }

    /** The registry entry for a requested model, or null when unknown — the
     * caller answers 404 without forwarding anything. */
    public ModelEntry resolve(String requestedModel) {
        return registry.resolve(requestedModel).orElse(null);
    }

    public List<RouteAttempt> plan(String requestedModel) {
        ModelEntry home = registry.resolve(requestedModel)
                .orElseThrow(() -> new RouteRefusedException("unknown model: " + requestedModel));
        ModelEntry failover = home.failover() == null ? null
                : registry.resolve(home.failover()).orElse(null);

        boolean homeConfigured = providers.find(home.provider()).isPresent();
        boolean failoverConfigured = failover != null
                && providers.find(failover.provider()).isPresent();

        // An unconfigured home provider is a config error, not an outage: the
        // pair exists for a provider that is down, and silently serving the
        // other provider's model under this one's name would hide the missing
        // key from the operator and hand the client output it never asked for.
        if (!homeConfigured) {
            throw new RouteRefusedException("provider not configured: " + home.provider());
        }
        if (!breakers.forProvider(home.provider()).allows()) {
            // Nowhere better to go: an open circuit with no failover pair
            // still routes home — the breaker is a preference, never a pin.
            return failoverConfigured
                    ? List.of(attempt(failover, "failover"))
                    : List.of(attempt(home, "home"));
        }
        List<RouteAttempt> attempts = new ArrayList<>(2);
        attempts.add(attempt(home, "home"));
        if (failoverConfigured) {
            attempts.add(attempt(failover, "failover"));
        }
        return List.copyOf(attempts);
    }

    private RouteAttempt attempt(ModelEntry entry, String routeReason) {
        ProviderConfig config = providers.find(entry.provider())
                .orElseThrow(() -> new RouteRefusedException("provider not configured: " + entry.provider()));
        return new RouteAttempt(entry.provider(), config, entry.modelId(), routeReason);
    }
}
