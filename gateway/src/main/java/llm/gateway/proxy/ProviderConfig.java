package llm.gateway.proxy;

import java.net.URI;

/** Single-provider phase-1 config; becomes the model-registry lookup in phase 3. */
public record ProviderConfig(String name, URI endpoint, String apiKey) {
}
