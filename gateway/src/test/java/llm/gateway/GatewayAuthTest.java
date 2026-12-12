package llm.gateway;

import llm.contract.KeyPolicy;
import llm.gateway.auth.StaticKeyPolicySource;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.EnforcementConfig;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.route.Breakers;
import llm.gateway.testsupport.FakeKeyPolicySource;
import llm.gateway.testsupport.FakeProvider;
import llm.gateway.testsupport.FakeRedisClient;
import llm.gateway.testsupport.Fixtures;
import llm.gateway.testsupport.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayAuthTest {

    private FakeProvider provider;
    private HttpGatewayServer gateway;
    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) gateway.close();
        if (provider != null) provider.close();
    }

    private void boot(FakeProvider fake) throws IOException {
        provider = fake;
        Metrics metrics = new Metrics();
        // Every key this suite registers is unlimited, so enforcement is
        // never asked; an unexpected call finds no scripted reply and fails
        // the test rather than pass.
        Enforcement neverAsked = new Enforcement(new FakeRedisClient(List.of(), Set.of()),
                Clock.systemUTC(), new EnforcementConfig(200_000), metrics, LogCapture.silent());
        Breakers breakers = new Breakers(Clock.systemUTC());
        gateway = new HttpGatewayServer(0, new MessagesHandler(policies,
                Fixtures.registry(),
                Fixtures.providers(new ProviderConfig("glm",
                        fake.baseUri().resolve("/v1/messages"), "provider-key")),
                new AnthropicProviderClient(), breakers,
                metrics, neverAsked, event -> { }, LogCapture.silent()),
                new ModelsHandler(policies, Fixtures.registry(), LogCapture.silent()),
                new AdminBreakersHandler(breakers, Fixtures.registry(), null, LogCapture.silent()),
                metrics);
    }

    private HttpResponse<String> post(String token, String model) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + token)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(
                                ("{\"model\":\"" + model + "\",\"messages\":[]}")
                                        .getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void unknownKeyGetsAnthropic401AndNeverDialsProvider() throws Exception {
        boot(FakeProvider.startJson(200, "{}"));
        HttpResponse<String> response = post("sk-llm-unknown", "glm-4.6");
        assertEquals(401, response.statusCode());
        assertTrue(response.body().contains("authentication_error"));
        assertTrue(provider.capturedRequests().isEmpty());
    }

    @Test
    void disallowedModelGetsAnthropic403AndNeverDialsProvider() throws Exception {
        policies.put("sk-llm-good", new KeyPolicy(3, 1, "t", List.of("glm-4.6"), 0, 0, 0, false));
        boot(FakeProvider.startJson(200, "{}"));
        HttpResponse<String> response = post("sk-llm-good", "deepseek-v4-pro");
        assertEquals(403, response.statusCode());
        assertTrue(response.body().contains("permission_error"));
        assertTrue(provider.capturedRequests().isEmpty());
    }

    @Test
    void allowAllWildcardPassesAnyModel() throws Exception {
        // "*" admits any registered model — unregistered names 404 before the
        // allowlist is ever consulted.
        policies.put("sk-llm-star", new KeyPolicy(4, 1, "t", List.of("*"), 0, 0, 0, false));
        boot(FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":1}}"));
        assertEquals(200, post("sk-llm-star", "glm-4.6").statusCode());
    }
}
