package llm.gateway;

import llm.contract.ModelRegistry;
import llm.contract.RegistryCodec;
import llm.contract.UsageJson;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.auth.PostgresKeyPolicySource;
import llm.gateway.auth.StaticKeyPolicySource;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.Providers;
import llm.gateway.route.Breakers;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The gateway process: an Anthropic-compatible front door for the model
 * fleet. Serves /v1/messages by authenticating a virtual key, resolving
 * the requested model through the registry, forwarding to a provider
 * with at most one failover hop, and streaming the provider's bytes back
 * untouched while metering usage. A provider whose key is missing is
 * logged loudly and excluded from routing — never a silent fallback.
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        Map<String, ProviderConfig> configs = new LinkedHashMap<>();
        configure(configs, "glm",
                env("GLM_API_KEY", null),
                env("GLM_BASE_URL", "https://open.bigmodel.cn/api/anthropic"));
        configure(configs, "deepseek",
                env("DEEPSEEK_API_KEY", null),
                env("DEEPSEEK_BASE_URL", "https://api.deepseek.com/anthropic"));
        String authMode = env("LLM_AUTH_MODE", "postgres");
        KeyPolicySource authSource = "static".equals(authMode)
                ? new StaticKeyPolicySource(env("GATEWAY_STATIC_KEY", null))
                : new PostgresKeyPolicySource(
                        env("LLM_PG_URL", "jdbc:postgresql://postgres:5432/llm"),
                        env("LLM_PG_USER", "postgres"),
                        env("LLM_PG_PASSWORD", null));
        if (!"static".equals(authMode) && env("LLM_PG_PASSWORD", null) == null) {
            System.err.println("FATAL: LLM_PG_PASSWORD not set in postgres mode — fail-closed");
        }
        String registryPath = env("REGISTRY_PATH", "/etc/llm/registry/registry.yaml");
        ModelRegistry registry;
        try {
            registry = RegistryCodec.parse(Files.readString(Path.of(registryPath)));
        } catch (Exception e) {
            System.err.println("FATAL: registry unparseable at " + registryPath + " — " + e.getMessage());
            return;
        }
        System.out.println("registry loaded: " + registry.models().size()
                + " models, version " + registry.version());
        Metrics metrics = new Metrics();
        int port = Integer.parseInt(env("GATEWAY_PORT", "8080"));
        HttpGatewayServer server = new HttpGatewayServer(port,
                new MessagesHandler(authSource, registry, new Providers(configs),
                        new AnthropicProviderClient(), new Breakers(Clock.systemUTC()), metrics,
                        event -> System.out.println(UsageJson.serialize(event))),
                metrics);
        System.out.println("gateway listening on " + port + " -> "
                + configs.keySet().stream().map(name -> name + ":" + configs.get(name).endpoint())
                        .reduce((a, b) -> a + ", " + b).orElse("no providers"));
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }

    private static void configure(Map<String, ProviderConfig> configs, String name,
                                  String apiKey, String baseUrl) {
        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("PROVIDER NOT CONFIGURED, NOT ROUTING TO IT: " + name);
            return;
        }
        configs.put(name, new ProviderConfig(name, URI.create(baseUrl + "/v1/messages"), apiKey));
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
