package llm.gateway;

import llm.contract.UsageJson;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.auth.PostgresKeyPolicySource;
import llm.gateway.auth.StaticKeyPolicySource;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;

import java.net.URI;

/** Env: GATEWAY_PORT (8080), GLM_BASE_URL, GLM_API_KEY, LLM_AUTH_MODE
 * (postgres|static), LLM_PG_URL/USER/PASSWORD, GATEWAY_STATIC_KEY
 * (static mode only). */
public final class Main {

    public static void main(String[] args) throws Exception {
        String apiKey = env("GLM_API_KEY", null);
        if (apiKey == null) {
            System.err.println("FATAL: GLM_API_KEY not set — refusing to route (fail-closed, D11)");
        }
        String authMode = env("LLM_AUTH_MODE", "postgres");
        KeyPolicySource authSource = "static".equals(authMode)
                ? new StaticKeyPolicySource(env("GATEWAY_STATIC_KEY", null))
                : new PostgresKeyPolicySource(
                        env("LLM_PG_URL", "jdbc:postgresql://postgres:5432/llm"),
                        env("LLM_PG_USER", "postgres"),
                        env("LLM_PG_PASSWORD", null));
        if (!"static".equals(authMode) && env("LLM_PG_PASSWORD", null) == null) {
            System.err.println("FATAL: LLM_PG_PASSWORD not set in postgres mode — fail-closed (D11)");
        }
        ProviderConfig config = new ProviderConfig("glm",
                URI.create(env("GLM_BASE_URL", "https://open.bigmodel.cn/api/anthropic") + "/v1/messages"),
                apiKey);
        Metrics metrics = new Metrics();
        int port = Integer.parseInt(env("GATEWAY_PORT", "8080"));
        HttpGatewayServer server = new HttpGatewayServer(port,
                new MessagesHandler(authSource,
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
