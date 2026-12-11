package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import llm.contract.KeyPolicy;
import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;
import llm.contract.PriceEntry;
import llm.contract.UsageEvent;
import llm.gateway.auth.StaticKeyPolicySource;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.EnforcementConfig;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.Providers;
import llm.gateway.route.Breakers;
import llm.gateway.testsupport.FakeKeyPolicySource;
import llm.gateway.testsupport.FakeRedisClient;
import llm.gateway.testsupport.Fixtures;
import llm.gateway.testsupport.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The listing endpoint: what a key is told it may use must be exactly what the
 * messages path would let it use — same set, same rule — and asking costs
 * nothing, so a key whose budget is spent can still see its options.
 */
class ModelsHandlerTest {

    private static final String KEY = "sk-test";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpGatewayServer gateway;
    private FakeRedisClient redis;
    private final List<UsageEvent> events = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {
        if (gateway != null) {
            gateway.close();
        }
    }

    @Test
    void listsEveryIdForAnUnrestrictedKey() throws Exception {
        boot(registry("2026-12-10.1"), policy(List.of("*"), 0));

        JsonNode body = get(200, KEY);

        assertEquals(List.of("claude-sonnet-4-6", "deepseek-v4-pro", "glm-4.6", "glm-5.3"), ids(body));
        assertEquals("claude-sonnet-4-6", body.path("first_id").asText());
        assertEquals("glm-5.3", body.path("last_id").asText());
        assertFalse(body.path("has_more").asBoolean());
        assertEquals("2026-12-10T00:00:00Z", body.path("data").get(0).path("created_at").asText());
        assertEquals("model", body.path("data").get(0).path("type").asText());
    }

    @Test
    void anAliasIsListedForAKeyAllowedItsTarget() throws Exception {
        boot(registry("2026-12-10.1"), policy(List.of("glm-4.6"), 0));

        JsonNode body = get(200, KEY);

        assertEquals(List.of("claude-sonnet-4-6", "glm-4.6"), ids(body));
    }

    @Test
    void aKeyAllowedOnlyTheAliasSeesNothingAndIsStillRefusedIt() throws Exception {
        boot(registry("2026-12-10.1"), policy(List.of("claude-sonnet-4-6"), 0));

        assertEquals(List.of(), ids(get(200, KEY)));

        // The same key on the messages path: the list must not have promised it.
        HttpResponse<byte[]> refused = post("/v1/messages", KEY,
                "{\"model\":\"claude-sonnet-4-6\",\"max_tokens\":1,\"messages\":[]}");
        assertEquals(403, refused.statusCode());
    }

    @Test
    void anUnknownKeyAnswersTheSameUnauthorizedBodyAsTheMessagesPath() throws Exception {
        boot(registry("2026-12-10.1"), policy(List.of("*"), 0));

        byte[] fromListing = get(401, "wrong-key").toString().getBytes();
        HttpResponse<byte[]> messages = post("/v1/messages", "wrong-key",
                "{\"model\":\"glm-5.3\",\"max_tokens\":1,\"messages\":[]}");

        assertEquals(401, messages.statusCode());
        assertEquals(MAPPER.readTree(messages.body()), MAPPER.readTree(fromListing));
    }

    @Test
    void anythingButGetIsRefused() throws Exception {
        boot(registry("2026-12-10.1"), policy(List.of("*"), 0));

        for (String method : List.of("POST", "PUT", "DELETE")) {
            HttpResponse<byte[]> response = send(method, "/v1/models", KEY, "{}");
            assertEquals(405, response.statusCode(), method);
            assertEquals("invalid_request_error",
                    MAPPER.readTree(response.body()).path("error").path("type").asText());
        }
    }

    @Test
    void listingIsNeitherMeteredNorEnforced() throws Exception {
        // A Redis that would throw on any call and a budget-bearing key: the
        // messages path would 503 here, the listing must not touch either.
        KeyPolicy capped = policy(List.of("*"), 100);
        boot(registry("2026-12-10.1"), capped);

        get(200, KEY);

        assertEquals(List.of(), redis.calls());
        assertEquals(0, events.size());
    }

    @Test
    void aSpentKeyStillSeesItsOptions() throws Exception {
        // Enforcement denies every budget check, so the messages path would 429.
        KeyPolicy capped = policy(List.of("glm-5.3"), 1);
        boot(registry("2026-12-10.1"), capped);
        HttpResponse<byte[]> refused = post("/v1/messages", KEY,
                "{\"model\":\"glm-5.3\",\"max_tokens\":1,\"messages\":[]}");
        assertTrue(refused.statusCode() == 429 || refused.statusCode() == 503,
                "expected the messages path to refuse, got " + refused.statusCode());

        assertEquals(List.of("glm-5.3"), ids(get(200, KEY)));
    }

    // --- harness -----------------------------------------------------------

    private void boot(ModelRegistry registry, KeyPolicy keyPolicy) {
        FakeKeyPolicySource policies = new FakeKeyPolicySource();
        policies.put(KEY, keyPolicy);
        Metrics metrics = new Metrics();
        // Budget counters are unreachable, so the messages path fails closed
        // (503) while the listing, which never asks Redis, still answers.
        redis = new FakeRedisClient(List.of(), Set.of("budget:"));
        Enforcement enforcement = new Enforcement(redis, Clock.systemUTC(),
                new EnforcementConfig(200_000), metrics, LogCapture.silent());
        // A configured glm provider pointing nowhere: routing must succeed so the
        // messages path can reach enforcement, and no request ever gets forwarded.
        ProviderConfig unreachable = new ProviderConfig("glm",
                URI.create("http://127.0.0.1:1/v1/messages"), "k");
        Breakers breakers = new Breakers(Clock.systemUTC());
        MessagesHandler messages = new MessagesHandler(policies, registry,
                Fixtures.providers(unreachable),
                new AnthropicProviderClient(), breakers, metrics, enforcement,
                events::add, LogCapture.silent());
        try {
            gateway = new HttpGatewayServer(0, messages,
                    new ModelsHandler(policies, registry, LogCapture.silent()),
                    new AdminBreakersHandler(breakers, registry, null, LogCapture.silent()), metrics);
        } catch (IOException e) {
            throw new AssertionError("cannot bind", e);
        }
    }

    /** A fleet with one alias, priced so the registry parses. */
    private static ModelRegistry registry(String version) {
        Map<String, ModelEntry> models = new LinkedHashMap<>();
        models.put("glm-4.6", new ModelEntry("glm-4.6", "glm", "glm-4.6", "deepseek-v4-pro"));
        models.put("glm-5.3", new ModelEntry("glm-5.3", "glm", "glm-5.3", "deepseek-v4-pro"));
        models.put("deepseek-v4-pro",
                new ModelEntry("deepseek-v4-pro", "deepseek", "deepseek-v4-pro", "glm-4.6"));
        models.put("claude-sonnet-4-6",
                new ModelEntry("claude-sonnet-4-6", "glm", "glm-4.6", "deepseek-v4-pro"));
        Map<String, PriceEntry> prices = new LinkedHashMap<>();
        BigDecimal one = java.math.BigDecimal.ONE;
        for (String id : models.keySet()) {
            prices.put(id, new PriceEntry("USD", one, one, one, one));
        }
        return new ModelRegistry(version, Map.copyOf(models),
                Map.of("glm", List.of("streaming"), "deepseek", List.of("streaming")),
                Map.copyOf(prices));
    }

    private static KeyPolicy policy(List<String> allowlist, long dailyBudgetCents) {
        return new KeyPolicy(7, 3, "listing", allowlist, dailyBudgetCents, 0, 0, false);
    }

    private JsonNode get(int expectedStatus, String token) throws Exception {
        HttpResponse<byte[]> response = send("GET", "/v1/models", token, null);
        assertEquals(expectedStatus, response.statusCode(), new String(response.body()));
        return MAPPER.readTree(response.body());
    }

    private HttpResponse<byte[]> post(String path, String token, String body) throws Exception {
        return send("POST", path, token, body);
    }

    private HttpResponse<byte[]> send(String method, String path, String token, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(gateway.baseUrl() + path))
                .header("authorization", "Bearer " + token);
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("content-type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static List<String> ids(JsonNode body) {
        List<String> ids = new ArrayList<>();
        body.path("data").forEach(row -> ids.add(row.path("id").asText()));
        return ids;
    }
}
