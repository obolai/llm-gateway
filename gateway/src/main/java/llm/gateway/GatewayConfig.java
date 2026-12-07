package llm.gateway;

import llm.contract.ModelRegistry;
import llm.contract.RegistryCodec;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.auth.PostgresKeyPolicySource;
import llm.gateway.auth.StaticKeyPolicySource;
import llm.gateway.proxy.ProviderConfig;
import llm.log.Log;
import llm.log.StartupFailures;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Everything the gateway needs before it can serve, read once from the
 * environment. Loading either completes or follows the one startup-failure
 * rule — one ERROR line, exit code 2 — so a gateway with a broken config
 * never gets far enough to serve.
 */
public record GatewayConfig(int port, KeyPolicySource authSource, ModelRegistry registry,
                            Map<String, ProviderConfig> providers,
                            Map<String, String> providerUrls) {     // name → base URL, sorted

    private static final String DEFAULT_REGISTRY_PATH = "/etc/llm/registry/registry.yaml";

    /** name → default base URL; iteration order is the provider declaration order. */
    private static final Map<String, String> DEFAULT_BASE_URLS = defaults();

    private static Map<String, String> defaults() {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put("glm", "https://open.bigmodel.cn/api/anthropic");
        defaults.put("deepseek", "https://api.deepseek.com/anthropic");
        return Collections.unmodifiableMap(defaults);
    }

    public static GatewayConfig load(Map<String, String> env, Log log, StartupFailures failures) {
        int port = port(env, failures);
        KeyPolicySource authSource = authSource(env, failures);
        log.info("starting", "port", port);
        ProviderSetup startup = providers(env, log, failures);
        ModelRegistry registry = registry(env, log, failures);
        return new GatewayConfig(port, authSource, registry, startup.configs(), startup.urls());
    }

    private static int port(Map<String, String> env, StartupFailures failures) {
        String value = env(env, "GATEWAY_PORT", "8080");
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw failures.fail("GATEWAY_PORT '" + value + "' is not a port number");
        }
    }

    /** Postgres is the real mode; static is the bootstrap mode that needs no database. */
    private static KeyPolicySource authSource(Map<String, String> env, StartupFailures failures) {
        String authMode = env(env, "LLM_AUTH_MODE", "postgres");
        if ("static".equals(authMode)) {
            // A blank key stays blank on purpose: it fails closed at request time.
            return new StaticKeyPolicySource(env(env, "GATEWAY_STATIC_KEY", null));
        }
        String password = env(env, "LLM_PG_PASSWORD", null);
        if (password == null) {
            throw failures.fail("LLM_PG_PASSWORD not set in postgres mode");
        }
        return new PostgresKeyPolicySource(
                env(env, "LLM_PG_URL", "jdbc:postgresql://postgres:5432/llm"),
                env(env, "LLM_PG_USER", "postgres"),
                password);
    }

    /** The configured provider half of startup: routing configs plus the sorted base URLs. */
    private record ProviderSetup(Map<String, ProviderConfig> configs, Map<String, String> urls) {
    }

    private static ProviderSetup providers(Map<String, String> env, Log log, StartupFailures failures) {
        Map<String, ProviderConfig> configs = new LinkedHashMap<>();
        Map<String, String> urls = new TreeMap<>();
        for (Map.Entry<String, String> provider : DEFAULT_BASE_URLS.entrySet()) {
            String name = provider.getKey();
            String var = name.toUpperCase(Locale.ROOT);
            String apiKey = env(env, var + "_API_KEY", null);
            if (apiKey == null) {
                log.warn("provider_not_configured", "provider", name);
                continue;
            }
            String baseUrl = env(env, var + "_BASE_URL", provider.getValue());
            URI endpoint;
            try {
                endpoint = URI.create(baseUrl + "/v1/messages");
            } catch (IllegalArgumentException e) {
                throw failures.fail(var + "_BASE_URL is not a valid URL");
            }
            configs.put(name, new ProviderConfig(name, endpoint, apiKey));
            urls.put(name, baseUrl);
        }
        return new ProviderSetup(configs, urls);
    }

    private static ModelRegistry registry(Map<String, String> env, Log log, StartupFailures failures) {
        String path = env(env, "REGISTRY_PATH", DEFAULT_REGISTRY_PATH);
        String yaml;
        try {
            yaml = Files.readString(Path.of(path));
        } catch (IOException | RuntimeException e) {
            throw failures.fail("registry unreadable at " + path);
        }
        ModelRegistry registry;
        try {
            registry = RegistryCodec.parse(yaml);
        } catch (RuntimeException e) {
            throw failures.fail("registry unparseable at " + path, e);
        }
        log.info("registry_loaded", "models", registry.models().size(), "version", registry.version());
        return registry;
    }

    /** A blank value counts as unset — a set-but-empty variable configures nothing. */
    private static String env(Map<String, String> env, String name, String fallback) {
        String value = env.get(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
