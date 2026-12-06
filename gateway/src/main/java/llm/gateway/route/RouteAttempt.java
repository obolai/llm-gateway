package llm.gateway.route;

import llm.gateway.proxy.ProviderConfig;

/**
 * One planned provider hop: which provider, with which config, under which
 * provider-side model id, and why the request went there.
 *
 * @param routeReason "home" (the registry primary) or "failover"
 */
public record RouteAttempt(String provider, ProviderConfig config, String modelId, String routeReason) {
}
