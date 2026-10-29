package llm.gateway;

import llm.contract.KeyPolicy;
import llm.contract.UsageEvent;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.route.Breakers;
import llm.gateway.testsupport.FakeKeyPolicySource;
import llm.gateway.testsupport.FakeProvider;
import llm.gateway.testsupport.Fixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end routing behavior on canned providers: unknown models never reach
 * a provider, aliases inherit their target's permission, a retryable home
 * failure fails over with the model re-addressed and the usage event telling
 * the truth about it, and an open circuit stops dialing the dead provider.
 */
class GatewayRoutingTest {

    private static final String STATIC_KEY = "sk-llm-route";

    private FakeProvider glm;
    private FakeProvider deepseek;
    private HttpGatewayServer gateway;
    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    private final List<UsageEvent> events = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) gateway.close();
        if (glm != null) glm.close();
        if (deepseek != null) deepseek.close();
    }

    /** Boots with both providers wired to the given fakes (null = not configured). */
    private void boot(FakeProvider glmFake, FakeProvider deepseekFake, List<String> allowlist)
            throws IOException {
        glm = glmFake;
        deepseek = deepseekFake;
        policies.put(STATIC_KEY, new KeyPolicy(9, 1, "routing", allowlist, 0, 0, false));
        List<ProviderConfig> configs = new ArrayList<>();
        if (glmFake != null) {
            configs.add(new ProviderConfig("glm", glmFake.baseUri().resolve("/v1/messages"), "k1"));
        }
        if (deepseekFake != null) {
            configs.add(new ProviderConfig("deepseek",
                    deepseekFake.baseUri().resolve("/v1/messages"), "k2"));
        }
        Metrics metrics = new Metrics();
        gateway = new HttpGatewayServer(0, new MessagesHandler(policies, Fixtures.registry(),
                Fixtures.providers(configs.toArray(new ProviderConfig[0])),
                new AnthropicProviderClient(), new Breakers(Clock.systemUTC()),
                metrics, events::add), metrics);
    }

    private HttpResponse<String> post(String model) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(
                                ("{\"model\":\"" + model + "\",\"messages\":[]}")
                                        .getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private UsageEvent awaitEvent() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5_000);
        while (events.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, events.size());
        return events.get(0);
    }

    @Test
    void unknownModelGets404BeforeAnyProviderCall() throws Exception {
        boot(FakeProvider.startJson(200, "{}"), FakeProvider.startJson(200, "{}"), List.of("*"));

        HttpResponse<String> response = post("no-such-model");

        assertEquals(404, response.statusCode());
        assertTrue(response.body().contains("invalid_request_error"));
        assertTrue(response.body().contains("not available on this gateway"));
        assertTrue(glm.capturedRequests().isEmpty());
        assertTrue(deepseek.capturedRequests().isEmpty());
    }

    @Test
    void aliasInheritsItsTargetsAllowlistEntry() throws Exception {
        // claude-sonnet-4-6 resolves to glm-4.6, so a key allowlisting glm-4.6
        // covers the alias — and an alias resolving to an unallowlisted model
        // is still denied. Aliases can never widen access.
        boot(FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":5}}"),
                FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":5}}"),
                List.of("glm-4.6"));

        assertEquals(200, post("claude-sonnet-4-6").statusCode());
        assertEquals(1, glm.capturedRequests().size());
        assertEquals(0, deepseek.capturedRequests().size());

        HttpResponse<String> denied = post("deepseek-v4-pro");
        assertEquals(403, denied.statusCode());
        assertEquals(1, glm.capturedRequests().size(), "denied alias must not dial a provider");
    }

    @Test
    void retryableHomeFailureFailsOverWithSplicedModelAndTruthfulUsage() throws Exception {
        boot(FakeProvider.startJson(500, "{\"error\":\"glm busy\"}"),
                FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":7,\"output_tokens\":3}}"),
                List.of("*"));

        HttpResponse<String> response = post("glm-5.3");

        assertEquals(200, response.statusCode());
        assertEquals(1, glm.capturedRequests().size());
        assertEquals(1, deepseek.capturedRequests().size());
        String forwarded = new String(deepseek.capturedRequests().get(0).body(),
                StandardCharsets.UTF_8);
        assertTrue(forwarded.contains("\"model\":\"deepseek-v4-pro\""),
                "failover hop must receive its own model id: " + forwarded);

        UsageEvent event = awaitEvent();
        assertEquals("glm-5.3", event.logicalModel());
        assertEquals("deepseek-v4-pro", event.providerModel());
        assertEquals("deepseek", event.provider());
        assertEquals("failover", event.routeReason());
        assertEquals(200, event.status());
    }

    @Test
    void exhaustedSingleAttemptPassesTheProviderResponseThroughVerbatim() throws Exception {
        String providerError = "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"boom\"}}";
        boot(FakeProvider.startJson(500, providerError), null, List.of("*"));

        HttpResponse<String> response = post("glm-5.3");

        assertEquals(500, response.statusCode());
        assertEquals(providerError, response.body());
        UsageEvent event = awaitEvent();
        assertEquals(500, event.status());
        assertEquals("home", event.routeReason());
    }

    @Test
    void unconfiguredPrimaryFailsOverToTheConfiguredPair() throws Exception {
        // Only glm is wired; a deepseek-home model must still serve — through
        // its configured failover pair — rather than refuse.
        boot(FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":2}}"), null, List.of("*"));

        HttpResponse<String> response = post("deepseek-v4-pro");

        assertEquals(200, response.statusCode());
        assertEquals(1, glm.capturedRequests().size());
        String forwarded = new String(glm.capturedRequests().get(0).body(), StandardCharsets.UTF_8);
        assertTrue(forwarded.contains("\"model\":\"glm-4.6\""),
                "failover hop must receive its own model id: " + forwarded);
        UsageEvent event = awaitEvent();
        assertEquals("failover", event.routeReason());
        assertEquals("glm", event.provider());
    }

    @Test
    void openCircuitStopsDialingTheDeadProvider() throws Exception {
        // glm always 500s; every request fails over to deepseek and succeeds.
        // After five consecutive glm failures the circuit opens and glm is no
        // longer dialed at all — its capture count freezes.
        boot(FakeProvider.startJson(500, "{\"error\":\"down\"}"),
                FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":1}}"),
                List.of("*"));

        for (int i = 0; i < 6; i++) {
            assertEquals(200, post("glm-5.3").statusCode(), "request " + i);
            events.clear();
        }

        assertEquals(5, glm.capturedRequests().size(),
                "after the breaker opens, glm receives no further calls");
        assertEquals(6, deepseek.capturedRequests().size());
    }
}
