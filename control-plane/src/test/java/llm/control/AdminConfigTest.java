package llm.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import llm.log.Log;
import llm.log.LogLevel;
import llm.log.StartupFailures;
import org.junit.jupiter.api.Test;

import java.io.IOException;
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
 * Admin startup reads the environment once and either produces a complete
 * config or follows the one failure rule — a single ERROR startup_failed
 * line, exit code 2 — so a control plane without its database or token
 * never serves.
 */
class AdminConfigTest {

    private static final Instant TIME = Instant.parse("2026-12-06T10:15:30.123Z");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<String> lines = new ArrayList<>();
    private final List<Integer> exits = new ArrayList<>();

    private Log logger() {
        return Log.to("admin", LogLevel.DEBUG, lines::add, Clock.fixed(TIME, ZoneOffset.UTC));
    }

    /** Failure lines land in the same sink as the lifecycle lines, as in production. */
    private StartupFailures failures() {
        Log bootstrap = Log.to("admin", LogLevel.ERROR, lines::add,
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

    private static Map<String, String> allVariables() {
        return env(
                "LLM_ADMIN_TOKEN", "admin-token",
                "LLM_PG_URL", "jdbc:postgresql://postgres:5432/llm",
                "LLM_PG_USER", "postgres",
                "LLM_PG_PASSWORD", "db-password",
                "LLM_ADMIN_PORT", "9090");
    }

    @Test
    void allVariablesPresentCarryOntoTheConfigAndTheStartingLine() {
        AdminConfig config = AdminConfig.load(allVariables(), logger(), failures());
        assertEquals("jdbc:postgresql://postgres:5432/llm", config.dbUrl());
        assertEquals("postgres", config.dbUser());
        assertEquals("db-password", config.dbPassword());
        assertEquals("admin-token", config.adminToken());
        assertEquals(9090, config.port());
        assertTrue(exits.isEmpty(), exits::toString);

        assertEquals(1, lines.size(), lines::toString);
        JsonNode starting = parse(lines.get(0));
        assertEquals("INFO", starting.path("level").asText());
        assertEquals("admin", starting.path("service").asText());
        assertEquals("starting", starting.path("event").asText());
        assertEquals(9090, starting.path("port").asInt());
    }

    @Test
    void portDefaultsTo8081WhenUnset() {
        Map<String, String> env = allVariables();
        env.remove("LLM_ADMIN_PORT");
        AdminConfig config = AdminConfig.load(env, logger(), failures());
        assertEquals(8081, config.port());
    }

    @Test
    void redisDefaultsToPointAtTheFleetRedis() {
        Map<String, String> env = allVariables();
        env.remove("REDIS_HOST");
        env.remove("REDIS_PORT");
        AdminConfig config = AdminConfig.load(env, logger(), failures());
        assertEquals("redis", config.redisHost());
        assertEquals(6379, config.redisPort());
    }

    @Test
    void redisOverridesCarryOntoTheConfig() {
        Map<String, String> env = allVariables();
        env.put("REDIS_HOST", "redis-2");
        env.put("REDIS_PORT", "6400");
        AdminConfig config = AdminConfig.load(env, logger(), failures());
        assertEquals("redis-2", config.redisHost());
        assertEquals(6400, config.redisPort());
    }

    @Test
    void aRedisPortNoSocketCanBindFailsFast() {
        Map<String, String> env = allVariables();
        env.put("REDIS_PORT", "70000");
        assertThrows(IllegalStateException.class,
                () -> AdminConfig.load(env, logger(), failures()));
        assertEquals("REDIS_PORT '70000' is not a port number",
                failureLine().path("detail").asText());
    }

    @Test
    void eachRequiredVariableBlankFailsFast() {
        for (String name : List.of("LLM_ADMIN_TOKEN", "LLM_PG_URL", "LLM_PG_USER", "LLM_PG_PASSWORD")) {
            lines.clear();
            exits.clear();
            Map<String, String> env = allVariables();
            env.put(name, "  ");
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> AdminConfig.load(env, logger(), failures()));
            assertEquals(name + " not set", e.getMessage());
            assertEquals(List.of(2), exits, exits::toString);
            assertEquals(1, lines.size(), lines::toString);
            assertEquals(name + " not set", failureLine().path("detail").asText());
        }
    }

    @Test
    void nonNumericPortFailsFast() {
        Map<String, String> env = allVariables();
        env.put("LLM_ADMIN_PORT", "x");
        assertThrows(IllegalStateException.class,
                () -> AdminConfig.load(env, logger(), failures()));
        assertEquals(List.of(2), exits, exits::toString);
        assertEquals("LLM_ADMIN_PORT 'x' is not a port number",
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
            Map<String, String> env = allVariables();
            env.put("LLM_ADMIN_PORT", port);

            assertThrows(IllegalStateException.class,
                    () -> AdminConfig.load(env, logger(), failures()));

            assertEquals(List.of(2), exits, exits::toString);
            assertEquals("LLM_ADMIN_PORT '" + port + "' is not a port number",
                    failureLine().path("detail").asText());
        }
    }

    @Test
    void aLongQuotedConfigValueIsCutToSixtyFourCharacters() {
        // A mis-pasted value in a port variable may be a secret. The detail
        // quotes enough to recognise the mistake and drops the rest.
        String value = "not-a-port-" + "x".repeat(64) + "SENTINEL_PORT_TAIL_5c1d";
        Map<String, String> env = allVariables();
        env.put("LLM_ADMIN_PORT", value);

        assertThrows(IllegalStateException.class,
                () -> AdminConfig.load(env, logger(), failures()));

        assertEquals("LLM_ADMIN_PORT '" + value.substring(0, 64) + "…' is not a port number",
                failureLine().path("detail").asText());
        assertTrue(lines.stream().noneMatch(l -> l.contains("SENTINEL_PORT_TAIL_5c1d")),
                () -> "the tail of the value was printed: " + lines);
    }
}
