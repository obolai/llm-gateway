package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import llm.contract.KeyPolicy;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.EnforcementConfig;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.route.Breakers;
import llm.gateway.route.CircuitBreaker;
import llm.gateway.testsupport.FakeKeyPolicySource;
import llm.gateway.testsupport.FakeProvider;
import llm.gateway.testsupport.FakeRedisClient;
import llm.gateway.testsupport.Fixtures;
import llm.gateway.testsupport.LogCapture;
import llm.gateway.testsupport.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The admin breaker routes: a read of every provider's live state on this
 * pod and a reset that clears one provider's memory, both behind the admin
 * bearer token — an absent or wrong token answers 401 always, virtual-key
 * traffic never reaches them, and a provider the registry does not name has
 * no breaker to reset.
 */
class AdminBreakersTest {

    private static final String KEY = "sk-llm-admin-test";
    private static final String ADMIN_TOKEN = "admin-secret";
    private static final String MESSAGES = "{\"model\":\"glm-5.3\",\"messages\":[]}";

    private final ObjectMapper json = new ObjectMapper();
    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    private final LogCapture logs = new LogCapture();
    private final HttpClient http = HttpClient.newHttpClient();

    private HttpGatewayServer gateway;
    private Breakers breakers;
    private FakeProvider glm;
    private FakeProvider deepseek;

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) gateway.close();
        if (glm != null) glm.close();
        if (deepseek != null) deepseek.close();
    }

    /** Boots with the given admin token over glm and deepseek fakes (null = none). */
    private void boot(Clock clock, String adminToken, FakeProvider glmFake, FakeProvider deepseekFake)
            throws IOException {
        glm = glmFake;
        deepseek = deepseekFake;
        policies.put(KEY, new KeyPolicy(9, 1, "admin-test", List.of("*"), 0, 0, 0, false));
        breakers = new Breakers(clock);
        Metrics metrics = new Metrics();
        // The key is unlimited, so enforcement is never asked; an unexpected
        // call finds no scripted reply and fails the test rather than pass.
        Enforcement neverAsked = new Enforcement(new FakeRedisClient(List.of(), Set.of()),
                Clock.systemUTC(), new EnforcementConfig(200_000), metrics, LogCapture.silent());
        gateway = new HttpGatewayServer(0,
                new MessagesHandler(policies, Fixtures.registry(), providers(glmFake, deepseekFake),
                        new AnthropicProviderClient(), breakers, metrics, neverAsked,
                        event -> { }, LogCapture.silent()),
                new ModelsHandler(policies, Fixtures.registry(), LogCapture.silent()),
                new AdminBreakersHandler(breakers, Fixtures.registry(), adminToken, logs.log()),
                metrics);
    }

    private static llm.gateway.proxy.Providers providers(FakeProvider glmFake, FakeProvider deepseekFake) {
        List<ProviderConfig> configs = new ArrayList<>();
        if (glmFake != null) {
            configs.add(new ProviderConfig("glm", glmFake.baseUri().resolve("/v1/messages"), "k1"));
        }
        if (deepseekFake != null) {
            configs.add(new ProviderConfig("deepseek",
                    deepseekFake.baseUri().resolve("/v1/messages"), "k2"));
        }
        return Fixtures.providers(configs.toArray(new ProviderConfig[0]));
    }

    private HttpResponse<String> admin(String method, String path, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create(gateway.baseUrl() + path))
                .header("content-type", "application/json");
        if (token != null) {
            request.header("authorization", "Bearer " + token);
        }
        return http.send(request.method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String model) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + KEY)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(
                                ("{\"model\":\"" + model + "\",\"messages\":[]}")
                                        .getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode row(JsonNode body, String provider) {
        for (JsonNode node : body) {
            if (provider.equals(node.path("provider").asText())) {
                return node;
            }
        }
        throw new AssertionError("no row for " + provider + " in " + body);
    }

    @Test
    void withoutOrWithTheWrongTokenEveryAdminRouteAnswers401() throws Exception {
        boot(Clock.systemUTC(), ADMIN_TOKEN,
                FakeProvider.startJson(429, "{\"error\":\"rate\"}"),
                FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":1}}"));

        HttpResponse<String> noToken = admin("GET", "/admin/breakers", null);
        assertEquals(401, noToken.statusCode());
        assertTrue(noToken.body().contains("authentication_error"));

        HttpResponse<String> wrongToken = admin("GET", "/admin/breakers", "not-the-token");
        assertEquals(401, wrongToken.statusCode());
        assertEquals(noToken.body(), wrongToken.body(), "the same refusal shape as any auth failure");

        HttpResponse<String> wrongReset = admin("POST", "/admin/breakers/glm/reset", "not-the-token");
        assertEquals(401, wrongReset.statusCode());

        assertEquals(200, admin("GET", "/admin/breakers", ADMIN_TOKEN).statusCode());
        assertEquals(200, admin("POST", "/admin/breakers/glm/reset", ADMIN_TOKEN).statusCode());

        JsonNode refused = logs.awaitCount("request", 3).get(0);
        assertEquals(401, refused.path("status").asInt());
        assertEquals("unauthorized", refused.path("reason").asText());
        assertEquals("/admin/breakers", refused.path("path").asText());
    }

    @Test
    void anAbsentTokenMeansTheAdminRoutesAlwaysAnswer401() throws Exception {
        // No token configured: the routes exist, fail closed, and the gateway
        // still serves traffic — the token is optional precisely because its
        // absence disables only these routes.
        boot(Clock.systemUTC(), null,
                FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":1}}"), null);

        assertEquals(401, admin("GET", "/admin/breakers", ADMIN_TOKEN).statusCode());
        assertEquals(401, admin("POST", "/admin/breakers/glm/reset", ADMIN_TOKEN).statusCode());
        assertEquals(200, post("glm-5.3").statusCode(), "the gateway itself is unaffected");
    }

    @Test
    void theVirtualKeyIsNotTheAdminToken() throws Exception {
        boot(Clock.systemUTC(), ADMIN_TOKEN,
                FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":1}}"), null);

        HttpResponse<String> asClient = admin("GET", "/admin/breakers", KEY);

        assertEquals(401, asClient.statusCode(), "a valid virtual key must not open the admin routes");
    }

    @Test
    void getRendersEveryStateShape() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-11T10:00:00Z"));
        boot(clock, ADMIN_TOKEN,
                FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":1}}"), null);

        JsonNode fresh = json.readTree(admin("GET", "/admin/breakers", ADMIN_TOKEN).body());
        assertEquals(2, fresh.size(), "the registry names glm and deepseek");
        for (JsonNode node : fresh) {
            assertEquals("closed", node.path("state").asText());
            assertEquals(0, node.path("streak").asInt());
            assertTrue(node.path("backoffUntil").isNull());
        }

        breakers.forProvider("glm").recordFailure(429);
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD; i++) {
            breakers.forProvider("deepseek").recordFailure();
        }
        JsonNode parked = json.readTree(admin("GET", "/admin/breakers", ADMIN_TOKEN).body());
        assertEquals("backoff", row(parked, "glm").path("state").asText());
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_1).toString(),
                row(parked, "glm").path("backoffUntil").asText());
        assertEquals("open", row(parked, "deepseek").path("state").asText());

        clock.advance(Duration.ofSeconds(10));
        JsonNode midPark = json.readTree(admin("GET", "/admin/breakers", ADMIN_TOKEN).body());
        assertEquals("backoff", row(midPark, "glm").path("state").asText(), "the park holds mid-window");
        assertEquals("open", row(midPark, "deepseek").path("state").asText());

        clock.advance(Duration.ofSeconds(21));
        JsonNode elapsed = json.readTree(admin("GET", "/admin/breakers", ADMIN_TOKEN).body());
        assertEquals("half-open", row(elapsed, "glm").path("state").asText(),
                "a backoff past its expiry renders as half-open");
        assertEquals("half-open", row(elapsed, "deepseek").path("state").asText(),
                "an open circuit past its window renders as half-open");
    }

    @Test
    void resettingABackedOffBreakerLetsTheNextRequestThrough() throws Exception {
        // glm answers 429 to everything: the first request parks it, later ones
        // fail over without dialing glm, and the reset is what lets glm be
        // asked again — the operator's "I know it is back" lever.
        boot(Clock.systemUTC(), ADMIN_TOKEN,
                FakeProvider.startJson(429, "{\"error\":\"rate\"}"),
                FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":1}}"));

        assertEquals(200, post("glm-5.3").statusCode());
        assertEquals(200, post("glm-5.3").statusCode());
        assertEquals(1, glm.capturedRequests().size(), "a parked provider is not dialed");

        JsonNode before = json.readTree(admin("GET", "/admin/breakers", ADMIN_TOKEN).body());
        assertEquals("backoff", row(before, "glm").path("state").asText());

        HttpResponse<String> reset = admin("POST", "/admin/breakers/glm/reset", ADMIN_TOKEN);
        assertEquals(200, reset.statusCode());
        JsonNode after = json.readTree(reset.body());
        assertEquals("glm", after.path("provider").asText());
        assertEquals("closed", after.path("state").asText());
        assertTrue(after.path("backoffUntil").isNull());

        assertEquals(200, post("glm-5.3").statusCode());
        assertEquals(2, glm.capturedRequests().size(), "the next request reaches glm again");
    }

    @Test
    void resetRefusesAProviderTheRegistryDoesNotName() throws Exception {
        boot(Clock.systemUTC(), ADMIN_TOKEN,
                FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":1}}"), null);

        HttpResponse<String> unknown = admin("POST", "/admin/breakers/minimax/reset", ADMIN_TOKEN);

        assertEquals(404, unknown.statusCode());
        assertTrue(unknown.body().contains("invalid_request_error"));

        HttpResponse<String> wrongMethod = admin("GET", "/admin/breakers/glm/reset", ADMIN_TOKEN);
        assertEquals(404, wrongMethod.statusCode());
        HttpResponse<String> noProvider = admin("POST", "/admin/breakers/reset", ADMIN_TOKEN);
        assertEquals(404, noProvider.statusCode());
    }
}
