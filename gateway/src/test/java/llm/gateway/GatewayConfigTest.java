package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import llm.contract.ModelRegistry;
import llm.contract.RegistryCodec;
import llm.gateway.auth.StaticKeyPolicySource;
import llm.log.Log;
import llm.log.LogLevel;
import llm.log.StartupFailures;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gateway startup reads the environment once and either produces a complete
 * config or follows the one failure rule — a single ERROR startup_failed
 * line, exit code 2 — with the lifecycle lines leveled and in order. The
 * registry under test is the real fleet registry, the same file the
 * deployed gateway parses.
 */
class GatewayConfigTest {

    private static final Path REGISTRY = Path.of("../model-registry/registry.yaml");

    private static final Instant TIME = Instant.parse("2026-12-06T10:15:30.123Z");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<String> lines = new ArrayList<>();
    private final List<Integer> exits = new ArrayList<>();

    private Log logger() {
        return Log.to("gateway", LogLevel.DEBUG, lines::add, Clock.fixed(TIME, ZoneOffset.UTC));
    }

    /** Failure lines land in the same sink as the lifecycle lines, as in production. */
    private StartupFailures failures() {
        Log bootstrap = Log.to("gateway", LogLevel.ERROR, lines::add,
                Clock.fixed(TIME, ZoneOffset.UTC));
        return new StartupFailures(bootstrap, exits::add);
    }

    private static Map<String, String> env(String... pairs) {
        Map<String, String> env = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            env.put(pairs[i], pairs[i + 1]);
        }
        return env;
    }

    private JsonNode parse(String line) {
        try {
            return JSON.readTree(line);
        } catch (IOException e) {
            throw new IllegalStateException("not a JSON log line: " + line, e);
        }
    }

    private JsonNode failureLine() {
        return lines.stream().map(this::parse)
                .filter(node -> "startup_failed".equals(node.path("event").asText()))
                .findFirst().orElseThrow(() -> new AssertionError("no startup_failed line: " + lines));
    }

    @Test
    void loadsProvidersAndRegistryWithLifecycleLines() throws IOException {
        Map<String, String> env = env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString());
        GatewayConfig config = GatewayConfig.load(env, logger(), failures());

        ModelRegistry expected = RegistryCodec.parse(Files.readString(REGISTRY));
        assertEquals(8080, config.port());
        assertEquals(expected, config.registry());
        assertTrue(config.authSource() instanceof StaticKeyPolicySource, "static mode");
        assertEquals(List.of("glm"), new ArrayList<>(config.providers().keySet()));
        assertEquals(List.of("glm"), new ArrayList<>(config.providerUrls().keySet()));
        assertEquals("https://open.bigmodel.cn/api/anthropic", config.providerUrls().get("glm"));
        assertTrue(exits.isEmpty(), exits::toString);

        List<String> events = lines.stream().map(this::parse)
                .map(node -> node.path("event").asText()).toList();
        assertEquals(List.of("starting", "provider_not_configured", "provider_not_configured",
                "registry_loaded"), events, lines::toString);

        JsonNode starting = parse(lines.get(0));
        assertEquals("INFO", starting.path("level").asText());
        assertEquals(8080, starting.path("port").asInt());
        JsonNode notConfigured = parse(lines.get(1));
        assertEquals("WARN", notConfigured.path("level").asText());
        assertEquals("deepseek", notConfigured.path("provider").asText());
        assertEquals("minimax", parse(lines.get(2)).path("provider").asText());
        JsonNode loaded = parse(lines.get(3));
        assertEquals("INFO", loaded.path("level").asText());
        assertEquals(expected.models().size(), loaded.path("models").asInt());
        assertEquals(expected.version(), loaded.path("version").asText());
    }

    @Test
    void theLoadedMapsCannotBeChangedAfterwards() {
        // The loaded config is handed to the server wiring as it is. A map
        // that could still be rewritten would let anyone reroute a provider
        // or repaint the listening line after startup has finished.
        GatewayConfig config = GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString()), logger(), failures());

        assertThrows(UnsupportedOperationException.class,
                () -> config.providers().put("deepseek", config.providers().get("glm")));
        assertThrows(UnsupportedOperationException.class,
                () -> config.providerUrls().put("deepseek", "https://api.deepseek.com/anthropic"));
    }

    @Test
    void postgresModeWithoutPasswordFailsFast() {
        Map<String, String> env = env("REGISTRY_PATH", REGISTRY.toString());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> GatewayConfig.load(env, logger(), failures()));
        assertEquals("LLM_PG_PASSWORD not set in postgres mode", e.getMessage());
        assertEquals(List.of(2), exits, exits::toString);
        assertEquals(1, lines.size(), lines::toString);
        JsonNode line = failureLine();
        assertEquals("ERROR", line.path("level").asText());
        assertEquals("startup_failed", line.path("event").asText());
        assertEquals("LLM_PG_PASSWORD not set in postgres mode", line.path("detail").asText());
    }

    @Test
    void staticModeNeedsNoDbPassword() {
        Map<String, String> env = env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString());
        GatewayConfig config = GatewayConfig.load(env, logger(), failures());
        assertTrue(config.authSource() instanceof StaticKeyPolicySource, "static mode");
        assertTrue(exits.isEmpty(), exits::toString);
    }

    @Test
    void theAdminTokenIsOptionalAndCarriedWhenSet() {
        // Absent, the admin breaker routes answer 401 always and the gateway
        // serves traffic as before; set, the token they answer to. A blank
        // value counts as unset.
        Map<String, String> base = env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString());
        assertNull(GatewayConfig.load(base, logger(), failures()).adminToken());
        assertEquals("admin-secret", GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString(),
                "LLM_ADMIN_TOKEN", "admin-secret"), logger(), failures()).adminToken());
        assertNull(GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString(),
                "LLM_ADMIN_TOKEN", "   "), logger(), failures()).adminToken());
    }

    @Test
    void unreachableRegistryFileFailsFast() {
        // A registry that cannot be read is one startup failure. "Unreadable"
        // covers a missing file and a file that cannot be opened; the attached
        // cause is what tells an operator which of the two it is.
        Map<String, String> env = env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", "/no/such/registry.yaml");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> GatewayConfig.load(env, logger(), failures()));
        assertEquals(List.of(2), exits, exits::toString);
        JsonNode line = failureLine();
        assertEquals("registry unreadable at /no/such/registry.yaml", line.path("detail").asText());
        assertTrue(line.path("error").asText().startsWith("java.nio.file.NoSuchFileException"),
                line.toString());
        assertTrue(line.hasNonNull("stack"), line.toString());
    }

    @Test
    void unparseableRegistryFailsFast() throws IOException {
        Path broken = Files.createTempFile("registry", ".yaml");
        Files.writeString(broken, "not: [valid");
        Map<String, String> env = env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", broken.toString());
        assertThrows(IllegalStateException.class,
                () -> GatewayConfig.load(env, logger(), failures()));
        assertEquals(List.of(2), exits, exits::toString);
        JsonNode line = failureLine();
        assertEquals("registry unparseable at " + broken, line.path("detail").asText());
        assertTrue(line.path("error").asText().startsWith("java.lang.IllegalArgumentException"),
                line.toString());
        assertTrue(line.hasNonNull("stack"), line.toString());
    }

    @Test
    void aProviderKeyThatCannotBeSentFailsFastAndIsNeverNamed() {
        // A key the HTTP client would refuse to send — a secret with a trailing
        // newline, or a control character inside it — fails startup. The line
        // names the variable and never the key: the value is a secret.
        String marker = "SENTINEL_PROVIDER_KEY_5c1d";
        for (String key : List.of("sk-" + marker + "\n", "sk-" + marker + "\u007Ftail")) {
            lines.clear();
            exits.clear();
            Map<String, String> env = env(
                    "LLM_AUTH_MODE", "static",
                    "GLM_API_KEY", key,
                    "REGISTRY_PATH", REGISTRY.toString());

            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> GatewayConfig.load(env, logger(), failures()));

            assertEquals("GLM_API_KEY is not a valid HTTP header value", e.getMessage());
            assertEquals(List.of(2), exits, exits::toString);
            List<String> events = lines.stream().map(this::parse)
                    .map(node -> node.path("event").asText()).toList();
            assertEquals(List.of("starting", "startup_failed"), events, lines::toString);
            JsonNode line = failureLine();
            assertEquals("ERROR", line.path("level").asText(), line.toString());
            assertEquals("GLM_API_KEY is not a valid HTTP header value", line.path("detail").asText());
            assertFalse(line.has("error"), "a refused key attaches nothing: " + line);
            assertTrue(lines.stream().noneMatch(l -> l.contains(marker)),
                    () -> "the key reached a log line: " + lines);
        }
    }

    @Test
    void nonNumericPortFailsFast() {
        Map<String, String> env = env(
                "LLM_AUTH_MODE", "static",
                "GATEWAY_PORT", "abc",
                "REGISTRY_PATH", REGISTRY.toString());
        assertThrows(IllegalStateException.class,
                () -> GatewayConfig.load(env, logger(), failures()));
        assertEquals(List.of(2), exits, exits::toString);
        assertEquals("GATEWAY_PORT 'abc' is not a port number",
                failureLine().path("detail").asText());
    }

    @Test
    void aPortNoSocketCanBindFailsFast() {
        // 70000 parses as an integer and 0 asks the OS for a port; neither is
        // a port to listen on. Startup says so in one line rather than dying
        // at bind time with a raw trace.
        for (String port : List.of("70000", "0")) {
            lines.clear();
            exits.clear();
            Map<String, String> env = env(
                    "LLM_AUTH_MODE", "static",
                    "GATEWAY_PORT", port,
                    "REGISTRY_PATH", REGISTRY.toString());

            assertThrows(IllegalStateException.class,
                    () -> GatewayConfig.load(env, logger(), failures()));

            assertEquals(List.of(2), exits, exits::toString);
            assertEquals(1, lines.size(), lines::toString);
            assertEquals("GATEWAY_PORT '" + port + "' is not a port number",
                    failureLine().path("detail").asText());
        }
    }

    @Test
    void aLongQuotedConfigValueIsCutToSixtyFourCharacters() {
        // A mis-pasted value in a port variable may be a secret. The detail
        // quotes enough to recognise the mistake and drops the rest.
        String value = "not-a-port-" + "x".repeat(64) + "SENTINEL_PORT_TAIL_5c1d";
        Map<String, String> env = env(
                "LLM_AUTH_MODE", "static",
                "GATEWAY_PORT", value,
                "REGISTRY_PATH", REGISTRY.toString());

        assertThrows(IllegalStateException.class,
                () -> GatewayConfig.load(env, logger(), failures()));

        assertEquals("GATEWAY_PORT '" + value.substring(0, 64) + "…' is not a port number",
                failureLine().path("detail").asText());
        assertTrue(lines.stream().noneMatch(l -> l.contains("SENTINEL_PORT_TAIL_5c1d")),
                () -> "the tail of the value was printed: " + lines);
    }

    @Test
    void providerUrlsCarryNoCredentials() {
        // The listening line prints every provider's endpoint, and a base URL
        // can carry userinfo or a query — either may hold a credential. The
        // config exposes scheme, host, port and path, and the line prints that.
        Map<String, String> env = env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "GLM_BASE_URL", "https://SENTINEL_USER_5c1d:SENTINEL_PASS_5c1d@glm.example.com:8443/api"
                        + "?key=SENTINEL_QUERY_5c1d",
                "REGISTRY_PATH", REGISTRY.toString());
        GatewayConfig config = GatewayConfig.load(env, logger(), failures());

        assertEquals("https://glm.example.com:8443/api", config.providerUrls().get("glm"));
        // The line the process writes once it is bound, rendered as it is there.
        logger().info("listening", "port", config.port(), "providers", config.providerUrls());
        assertTrue(lines.getLast().contains("\"providers\":{\"glm\":\"https://glm.example.com:8443/api\"}"),
                lines.getLast());
        assertTrue(lines.stream().noneMatch(l -> l.contains("SENTINEL_")),
                () -> "a credential from the base URL reached a line: " + lines);
    }

    @Test
    void unparseableBaseUrlFailsFast() {
        Map<String, String> glm = env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "GLM_BASE_URL", "http://exa mple.com",
                "REGISTRY_PATH", REGISTRY.toString());
        assertThrows(IllegalStateException.class,
                () -> GatewayConfig.load(glm, logger(), failures()));
        assertEquals(List.of(2), exits, exits::toString);
        assertEquals("GLM_BASE_URL is not a valid URL", failureLine().path("detail").asText());

        lines.clear();
        exits.clear();
        Map<String, String> deepseek = env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "DEEPSEEK_API_KEY", "sk-deepseek-test",
                "DEEPSEEK_BASE_URL", "http://exa mple.com",
                "REGISTRY_PATH", REGISTRY.toString());
        assertThrows(IllegalStateException.class,
                () -> GatewayConfig.load(deepseek, logger(), failures()));
        assertEquals(List.of(2), exits, exits::toString);
        assertEquals("DEEPSEEK_BASE_URL is not a valid URL", failureLine().path("detail").asText());
    }

    @Test
    void enforcementSettingsDefaultToTheInClusterRedis() {
        // Unset, the settings point where the deployed gateway finds its
        // counters — the in-cluster Redis, a modest pool, a two-second read,
        // a tenth-of-a-second publish borrow, a fifth of a dollar per
        // request — each value overridable.
        GatewayConfig config = GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString()), logger(), failures());

        assertEquals(new GatewayConfig.EnforcementSettings("redis", 6379, 8, 2000, 100, 200000),
                config.enforcement());

        GatewayConfig overrides = GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString(),
                "REDIS_HOST", "redis-elsewhere",
                "REDIS_PORT", "6380",
                "REDIS_POOL_SIZE", "16",
                "REDIS_READ_TIMEOUT_MS", "500",
                "USAGE_PUBLISH_ACQUIRE_TIMEOUT_MS", "250",
                "BUDGET_ESTIMATE_MICROS", "400000"), logger(), failures());

        assertEquals(new GatewayConfig.EnforcementSettings("redis-elsewhere", 6380, 16, 500, 250, 400000),
                overrides.enforcement());
    }

    @Test
    void aZeroPublishAcquireTimeoutIsAValidImmediateAttempt() {
        // Zero is deliberate, not a mistake: it makes every publish one
        // immediate pool attempt, so even a saturated pool never holds a
        // request. Startup accepts it as written.
        GatewayConfig config = GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString(),
                "USAGE_PUBLISH_ACQUIRE_TIMEOUT_MS", "0"), logger(), failures());

        assertEquals(0, config.enforcement().usagePublishAcquireTimeoutMs());
        assertTrue(exits.isEmpty(), exits::toString);
    }

    @Test
    void malformedEnforcementSettingsFailFast() {
        // These are plain numbers a socket or a budget rides on: a malformed
        // one is one startup failure like any other — a single ERROR line,
        // exit 2, the variable named — never a parse trace from mid-boot.
        for (String[] setting : List.of(new String[] {
                "REDIS_PORT", "not-a-port", "REDIS_PORT 'not-a-port' is not a port number"},
                new String[] {"REDIS_POOL_SIZE", "0", "REDIS_POOL_SIZE '0' is not an integer of at least 1"},
                new String[] {"REDIS_READ_TIMEOUT_MS", "-1",
                        "REDIS_READ_TIMEOUT_MS '-1' is not an integer of at least 1"},
                new String[] {"USAGE_PUBLISH_ACQUIRE_TIMEOUT_MS", "abc",
                        "USAGE_PUBLISH_ACQUIRE_TIMEOUT_MS 'abc' is not an integer of at least 0"},
                new String[] {"USAGE_PUBLISH_ACQUIRE_TIMEOUT_MS", "-1",
                        "USAGE_PUBLISH_ACQUIRE_TIMEOUT_MS '-1' is not an integer of at least 0"},
                new String[] {"BUDGET_ESTIMATE_MICROS", "abc",
                        "BUDGET_ESTIMATE_MICROS 'abc' is not an integer of at least 1"})) {
            lines.clear();
            exits.clear();
            Map<String, String> env = env(
                    "LLM_AUTH_MODE", "static",
                    "GLM_API_KEY", "sk-glm-test",
                    "REGISTRY_PATH", REGISTRY.toString(),
                    setting[0], setting[1]);

            assertThrows(IllegalStateException.class,
                    () -> GatewayConfig.load(env, logger(), failures()));

            assertEquals(List.of(2), exits, exits::toString);
            assertEquals(setting[2], failureLine().path("detail").asText());
        }
    }

    @Test
    void anEstimatePastWhatTheScriptsCanTakeFailsFast() {
        // An estimate past the sanity ceiling fails startup rather than being
        // clamped: a million dollars for one request is a configuration
        // mistake, and startup says so in one line.
        for (String estimate : List.of("100000000000000", "1000000000000000")) {
            lines.clear();
            exits.clear();
            Map<String, String> env = env(
                    "LLM_AUTH_MODE", "static",
                    "GLM_API_KEY", "sk-glm-test",
                    "REGISTRY_PATH", REGISTRY.toString(),
                    "BUDGET_ESTIMATE_MICROS", estimate);

            assertThrows(IllegalStateException.class,
                    () -> GatewayConfig.load(env, logger(), failures()));

            assertEquals(List.of(2), exits, exits::toString);
            assertEquals("BUDGET_ESTIMATE_MICROS '" + estimate
                            + "' is not an integer of at most 1000000000000",
                    failureLine().path("detail").asText());
        }

        // The bound itself is a value a deployment can still set.
        lines.clear();
        exits.clear();
        GatewayConfig atBound = GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString(),
                "BUDGET_ESTIMATE_MICROS", "1000000000000"), logger(), failures());

        assertEquals(1_000_000_000_000L, atBound.enforcement().budgetEstimateMicros());
        assertTrue(exits.isEmpty(), exits::toString);
    }

    @Test
    void debugBodiesIsOffByDefaultAndSilent() {
        GatewayConfig config = GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString()), logger(), failures());

        assertFalse(config.debugBodies());
        assertTrue(lines.stream().map(this::parse)
                        .noneMatch(node -> "debug_bodies_enabled".equals(node.path("event").asText())),
                lines::toString);
        assertTrue(exits.isEmpty(), exits::toString);
    }

    @Test
    void debugBodiesOnIsAcceptedAndWarnsExactlyOnce() {
        GatewayConfig config = GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", REGISTRY.toString(),
                "GATEWAY_DEBUG_BODIES", "true"), logger(), failures());

        assertTrue(config.debugBodies());
        List<JsonNode> warns = lines.stream().map(this::parse)
                .filter(node -> "debug_bodies_enabled".equals(node.path("event").asText())).toList();
        assertEquals(1, warns.size(), lines::toString);
        assertEquals("WARN", warns.get(0).path("level").asText(), lines::toString);
        assertTrue(exits.isEmpty(), exits::toString);
    }

    @Test
    void debugBodyCapDefaultsTo64KiBAndOverrides() {
        GatewayConfig def = GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GATEWAY_STATIC_KEY", "sk-static-test",
                "REGISTRY_PATH", REGISTRY.toString(),
                "GATEWAY_DEBUG_BODIES", "true"), logger(), failures());
        assertEquals(64 * 1024, def.debugBodyCapBytes());

        GatewayConfig big = GatewayConfig.load(env(
                "LLM_AUTH_MODE", "static",
                "GATEWAY_STATIC_KEY", "sk-static-test",
                "REGISTRY_PATH", REGISTRY.toString(),
                "GATEWAY_DEBUG_BODIES", "true",
                "GATEWAY_DEBUG_BODY_CAP_BYTES", "4194304"), logger(), failures());
        assertEquals(4_194_304, big.debugBodyCapBytes());
    }

    @Test
    void debugBodyCapGarbageFailsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> GatewayConfig.load(env(
                        "LLM_AUTH_MODE", "static",
                        "GATEWAY_STATIC_KEY", "sk-static-test",
                        "REGISTRY_PATH", REGISTRY.toString(),
                        "GATEWAY_DEBUG_BODY_CAP_BYTES", "abc"), logger(), failures()));
        assertTrue(e.getMessage().contains("GATEWAY_DEBUG_BODY_CAP_BYTES"), e.getMessage());
        assertEquals(List.of(2), exits, exits::toString);
    }

    @Test
    void debugBodiesGarbageFailsFast() {
        // The switch takes exactly true or false — no case folding, no 1/0.
        // A near-miss like True must not silently pick a side of the one
        // exposure this knob exists to make deliberate.
        for (String value : List.of("True", "1", "yes")) {
            lines.clear();
            exits.clear();
            Map<String, String> env = env(
                    "LLM_AUTH_MODE", "static",
                    "GLM_API_KEY", "sk-glm-test",
                    "REGISTRY_PATH", REGISTRY.toString(),
                    "GATEWAY_DEBUG_BODIES", value);

            assertThrows(IllegalStateException.class,
                    () -> GatewayConfig.load(env, logger(), failures()));

            assertEquals(List.of(2), exits, exits::toString);
            assertEquals("GATEWAY_DEBUG_BODIES '" + value + "' is not true or false",
                    failureLine().path("detail").asText());
        }
    }

    @Test
    void anEstimateOfZeroFailsFastBecauseItVoidsTheGate() {
        // An estimate of zero reserves nothing, so every concurrent request
        // sees current + 0 <= limit and passes: the cap stops gating anything
        // and a burst overspends it by N x actual. Startup refuses it.
        for (String estimate : List.of("0", "-1")) {
            lines.clear();
            exits.clear();
            Map<String, String> env = env(
                    "LLM_AUTH_MODE", "static",
                    "GLM_API_KEY", "sk-glm-test",
                    "REGISTRY_PATH", REGISTRY.toString(),
                    "BUDGET_ESTIMATE_MICROS", estimate);

            assertThrows(IllegalStateException.class,
                    () -> GatewayConfig.load(env, logger(), failures()));

            assertEquals(List.of(2), exits, exits::toString);
            assertEquals("BUDGET_ESTIMATE_MICROS '" + estimate + "' is not an integer of at least 1",
                    failureLine().path("detail").asText());
            assertEquals("ERROR", failureLine().path("level").asText());
        }
    }
}
