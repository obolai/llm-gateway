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
        assertEquals(List.of("starting", "provider_not_configured", "registry_loaded"), events,
                lines::toString);

        JsonNode starting = parse(lines.get(0));
        assertEquals("INFO", starting.path("level").asText());
        assertEquals(8080, starting.path("port").asInt());
        JsonNode notConfigured = parse(lines.get(1));
        assertEquals("WARN", notConfigured.path("level").asText());
        assertEquals("deepseek", notConfigured.path("provider").asText());
        JsonNode loaded = parse(lines.get(2));
        assertEquals("INFO", loaded.path("level").asText());
        assertEquals(expected.models().size(), loaded.path("models").asInt());
        assertEquals(expected.version(), loaded.path("version").asText());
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
    void unreachableRegistryFileFailsFast() {
        Map<String, String> env = env(
                "LLM_AUTH_MODE", "static",
                "GLM_API_KEY", "sk-glm-test",
                "REGISTRY_PATH", "/no/such/registry.yaml");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> GatewayConfig.load(env, logger(), failures()));
        assertEquals(List.of(2), exits, exits::toString);
        assertEquals("registry unreadable at /no/such/registry.yaml",
                failureLine().path("detail").asText());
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
}
