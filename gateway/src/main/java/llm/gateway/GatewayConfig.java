package llm.gateway;

import llm.contract.ModelRegistry;
import llm.contract.RegistryCodec;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.auth.PostgresKeyPolicySource;
import llm.gateway.auth.StaticKeyPolicySource;
import llm.gateway.body.DebugBodies;
import llm.gateway.proxy.ProviderConfig;
import llm.log.Log;
import llm.log.LogJson;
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
                            Map<String, String> providerUrls,     // name → base URL, credentials stripped, sorted
                            EnforcementSettings enforcement,
                            String adminToken,                   // null = the admin routes answer 401 always
                            boolean debugBodies,
                            int debugBodyCapBytes) {

    public GatewayConfig {
        // Copied and sealed, in the order given: the loaded config is shared
        // with the server wiring, and nothing may change it afterwards.
        providers = Collections.unmodifiableMap(new LinkedHashMap<>(providers));
        providerUrls = Collections.unmodifiableMap(new LinkedHashMap<>(providerUrls));
    }

    /**
     * Where the admission-time rate and budget counters live, and how much
     * one request reserves against them before the provider is called:
     * connection values for the enforcement Redis — the pool the usage-event
     * publish also borrows from, whose acquire wait is bounded separately —
     * plus the per-request spend estimate in micro-dollars. Plain values
     * only — the socket the client needs is the wiring's to open, not the
     * config's.
     */
    public record EnforcementSettings(String redisHost, int redisPort, int redisPoolSize,
                                      long redisReadTimeoutMs, long usagePublishAcquireTimeoutMs,
                                      long budgetEstimateMicros) {
    }

    private static final String DEFAULT_REGISTRY_PATH = "/etc/llm/registry/registry.yaml";

    /**
     * A sanity ceiling on the per-request estimate: a million dollars for one
     * request is a configuration mistake, not a reservation. It bounds what a
     * deployment may set and promises nothing about the arithmetic beyond it.
     */
    private static final long MAX_BUDGET_ESTIMATE_MICROS = 1_000_000_000_000L;

    /** The ports a socket can bind. */
    private static final int MIN_PORT = 1;
    private static final int MAX_PORT = 65535;

    /** name → default base URL; iteration order is the provider declaration order. */
    private static final Map<String, String> DEFAULT_BASE_URLS = defaults();

    private static Map<String, String> defaults() {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put("glm", "https://open.bigmodel.cn/api/anthropic");
        defaults.put("deepseek", "https://api.deepseek.com/anthropic");
        defaults.put("minimax", "https://api.minimax.cn/anthropic");
        return Collections.unmodifiableMap(defaults);
    }

    public static GatewayConfig load(Map<String, String> env, Log log, StartupFailures failures) {
        int port = port(env, failures);
        KeyPolicySource authSource = authSource(env, failures);
        log.info("starting", "port", port);
        boolean debugBodies = debugBodies(env, log, failures);
        int debugBodyCapBytes = debugBodyCapBytes(env, failures);
        ProviderSetup startup = providers(env, log, failures);
        ModelRegistry registry = registry(env, log, failures);
        return new GatewayConfig(port, authSource, registry, startup.configs(), startup.urls(),
                enforcementSettings(env, failures), env(env, "LLM_ADMIN_TOKEN", null),
                debugBodies, debugBodyCapBytes);
    }

    /**
     * The body debugger's switch: exactly true or false, nothing else. A
     * near-miss would silently pick a side of an exposure this knob exists
     * to make deliberate, so garbage is one startup failure like any other.
     * On, startup warns exactly once — the line is what names the exposure.
     */
    private static boolean debugBodies(Map<String, String> env, Log log, StartupFailures failures) {
        String value = env(env, "GATEWAY_DEBUG_BODIES", "false");
        if (!"true".equals(value) && !"false".equals(value)) {
            throw failures.fail("GATEWAY_DEBUG_BODIES '" + LogJson.echo(value) + "' is not true or false");
        }
        boolean enabled = "true".equals(value);
        if (enabled) {
            log.warn("debug_bodies_enabled", "capBytes", DebugBodies.MAX_BODY_BYTES);
        }
        return enabled;
    }

    /**
     * The body debugger's capture cap in bytes. Inspection traffic can far
     * exceed the conservative default, so the bound is the operator's to
     * raise deliberately; zero or negative or non-numeric is a startup
     * failure like any other knob.
     */
    private static int debugBodyCapBytes(Map<String, String> env, StartupFailures failures) {
        String value = env(env, "GATEWAY_DEBUG_BODY_CAP_BYTES", String.valueOf(DebugBodies.MAX_BODY_BYTES));
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw failures.fail("GATEWAY_DEBUG_BODY_CAP_BYTES '" + LogJson.echo(value) + "' is not a number");
        }
        if (parsed <= 0) {
            throw failures.fail("GATEWAY_DEBUG_BODY_CAP_BYTES '" + parsed + "' must be positive");
        }
        return parsed;
    }

    private static int port(Map<String, String> env, StartupFailures failures) {
        String value = env(env, "GATEWAY_PORT", "8080");
        if (!isPort(value)) {
            // The value is quoted in part: a port variable holding something
            // else may be holding a credential pasted into the wrong place.
            throw failures.fail("GATEWAY_PORT '" + LogJson.echo(value) + "' is not a port number");
        }
        return Integer.parseInt(value);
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

    /**
     * The enforcement half of startup: where the rate and budget counters
     * live and how much a request reserves. Values are plain numbers, so a
     * malformed one fails as any other startup failure — one line, exit 2 —
     * rather than as a parse trace mid-boot.
     */
    private static EnforcementSettings enforcementSettings(Map<String, String> env, StartupFailures failures) {
        String redisPort = env(env, "REDIS_PORT", "6379");
        if (!isPort(redisPort)) {
            throw failures.fail("REDIS_PORT '" + LogJson.echo(redisPort) + "' is not a port number");
        }
        return new EnforcementSettings(
                env(env, "REDIS_HOST", "redis"),
                Integer.parseInt(redisPort),
                intSetting(env, "REDIS_POOL_SIZE", "8", 1, failures),
                longSetting(env, "REDIS_READ_TIMEOUT_MS", "2000", 1, failures),
                // Zero is a real choice here, unlike the read timeout: it
                // makes each publish one immediate pool attempt, because a
                // publish is droppable in a way an enforcement check is not.
                longSetting(env, "USAGE_PUBLISH_ACQUIRE_TIMEOUT_MS", "100", 0, failures),
                // An estimate of zero reserves nothing: every concurrent
                // request then passes the cap and a burst overspends it ungated.
                longSetting(env, "BUDGET_ESTIMATE_MICROS", "200000", 1, MAX_BUDGET_ESTIMATE_MICROS, failures));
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
            if (!isHeaderValue(apiKey)) {
                // The key rides a request header, so anything the HTTP client
                // would refuse can never reach a provider. Named, never shown.
                throw failures.fail(var + "_API_KEY is not a valid HTTP header value");
            }
            String baseUrl = env(env, var + "_BASE_URL", provider.getValue());
            URI base;
            URI endpoint;
            try {
                base = URI.create(baseUrl);
                endpoint = URI.create(baseUrl + "/v1/messages");
            } catch (IllegalArgumentException e) {
                throw failures.fail(var + "_BASE_URL is not a valid URL");
            }
            configs.put(name, new ProviderConfig(name, endpoint, apiKey));
            urls.put(name, shownUrl(base));
        }
        return new ProviderSetup(configs, urls);
    }

    /**
     * The base URL as the listening line may show it: scheme, host, port and
     * path. Userinfo and query are left out — a URL is configuration, and
     * either can carry a credential.
     */
    private static String shownUrl(URI base) {
        String authority = base.getRawAuthority() == null ? "" : base.getRawAuthority();
        if (base.getRawUserInfo() != null) {
            authority = authority.substring(base.getRawUserInfo().length() + 1);
        }
        return base.getScheme() + "://" + authority + base.getRawPath();
    }

    private static ModelRegistry registry(Map<String, String> env, Log log, StartupFailures failures) {
        String path = env(env, "REGISTRY_PATH", DEFAULT_REGISTRY_PATH);
        String yaml;
        try {
            yaml = Files.readString(Path.of(path));
        } catch (IOException | RuntimeException e) {
            // The cause travels with the line: it is what separates a missing
            // file from one that cannot be opened.
            throw failures.fail("registry unreadable at " + path, e);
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

    /** Printable ASCII only — narrower than what the HTTP client takes, so such a value is always sent as written. */
    private static boolean isHeaderValue(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    /** A decimal number a socket can bind: 1 through 65535. */
    private static boolean isPort(String value) {
        try {
            int port = Integer.parseInt(value);
            return port >= MIN_PORT && port <= MAX_PORT;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** One whole-number setting an int can hold, failing startup in one line below the minimum. */
    private static int intSetting(Map<String, String> env, String name, String fallback, int minimum,
                                  StartupFailures failures) {
        String value = env(env, name, fallback);
        if (!isIntAtLeast(value, minimum)) {
            throw failures.fail(name + " '" + LogJson.echo(value) + "' is not an integer of at least " + minimum);
        }
        return Integer.parseInt(value);
    }

    /** As {@link #intSetting}, for values that can outgrow an int (time and money in small units). */
    private static long longSetting(Map<String, String> env, String name, String fallback, long minimum,
                                    StartupFailures failures) {
        return longSetting(env, name, fallback, minimum, Long.MAX_VALUE, failures);
    }

    /** As above, with a ceiling: a value past it fails startup exactly as one below the floor does. */
    private static long longSetting(Map<String, String> env, String name, String fallback, long minimum,
                                    long maximum, StartupFailures failures) {
        String value = env(env, name, fallback);
        if (!isLongAtLeast(value, minimum)) {
            throw failures.fail(name + " '" + LogJson.echo(value) + "' is not an integer of at least " + minimum);
        }
        long parsed = Long.parseLong(value);
        if (parsed > maximum) {
            throw failures.fail(name + " '" + LogJson.echo(value) + "' is not an integer of at most " + maximum);
        }
        return parsed;
    }

    private static boolean isIntAtLeast(String value, int minimum) {
        try {
            return Integer.parseInt(value) >= minimum;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isLongAtLeast(String value, long minimum) {
        try {
            return Long.parseLong(value) >= minimum;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
