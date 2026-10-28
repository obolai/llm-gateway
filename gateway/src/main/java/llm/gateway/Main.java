package llm.gateway;

import llm.contract.UsageJson;
import llm.gateway.auth.StaticKeyAuthenticator;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;

import java.net.URI;

/** Env: GATEWAY_PORT (8080), GATEWAY_STATIC_KEY, GLM_BASE_URL, GLM_API_KEY. */
public final class Main {

    public static void main(String[] args) throws Exception {
        String apiKey = env("GLM_API_KEY", null);
        if (apiKey == null) {
            System.err.println("FATAL: GLM_API_KEY not set — refusing to route (fail-closed, D11)");
        }
        ProviderConfig config = new ProviderConfig("glm",
                URI.create(env("GLM_BASE_URL", "https://api.z.ai/api/anthropic") + "/v1/messages"),
                apiKey);
        Metrics metrics = new Metrics();
        int port = Integer.parseInt(env("GATEWAY_PORT", "8080"));
        HttpGatewayServer server = new HttpGatewayServer(port,
                new MessagesHandler(new StaticKeyAuthenticator(env("GATEWAY_STATIC_KEY", null)),
                        config, new AnthropicProviderClient(), metrics,
                        event -> System.out.println(UsageJson.serialize(event))),
                metrics);
        System.out.println("gateway listening on " + port + " -> " + config.endpoint());
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
