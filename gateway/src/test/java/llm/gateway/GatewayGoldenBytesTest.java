package llm.gateway;

import llm.gateway.auth.StaticKeyPolicySource;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.EnforcementConfig;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.route.Breakers;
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
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gating test: a request that goes through the full gateway
 * must arrive at the provider byte-identical, with auth swapped and
 * anthropic-version forwarded faithfully.
 */
class GatewayGoldenBytesTest {

    private static final String STATIC_KEY = "sk-llm-golden";

    private FakeProvider provider;
    private HttpGatewayServer gateway;

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) {
            gateway.close();
        }
        if (provider != null) {
            provider.close();
        }
    }

    private void bootGateway(FakeProvider fake) throws IOException {
        ProviderConfig config = new ProviderConfig("glm",
                fake.baseUri().resolve("/v1/messages"), "provider-key");
        Metrics metrics = new Metrics();
        Breakers breakers = new Breakers(Clock.systemUTC());
        gateway = new HttpGatewayServer(0,
                new MessagesHandler(new StaticKeyPolicySource(STATIC_KEY), Fixtures.registry(),
                        Fixtures.providers(config), new AnthropicProviderClient(),
                        breakers, metrics, enforcement(metrics),
                        event -> { }, LogCapture.silent()),
                new ModelsHandler(new StaticKeyPolicySource(STATIC_KEY),
                        Fixtures.registry(), LogCapture.silent()),
                new AdminBreakersHandler(breakers, Fixtures.registry(), null, LogCapture.silent()),
                metrics);
    }

    /** Boots with no configured provider at all — the fail-closed shape. */
    private void bootGatewayWithoutProviders(FakeProvider fake) throws IOException {
        provider = fake;
        Metrics metrics = new Metrics();
        Breakers breakers = new Breakers(Clock.systemUTC());
        gateway = new HttpGatewayServer(0,
                new MessagesHandler(new StaticKeyPolicySource(STATIC_KEY), Fixtures.registry(),
                        Fixtures.providers(), new AnthropicProviderClient(),
                        breakers, metrics, enforcement(metrics),
                        event -> { }, LogCapture.silent()),
                new ModelsHandler(new StaticKeyPolicySource(STATIC_KEY),
                        Fixtures.registry(), LogCapture.silent()),
                new AdminBreakersHandler(breakers, Fixtures.registry(), null, LogCapture.silent()),
                metrics);
    }

    /**
     * Enforcement over a Redis that is never asked: the static key is
     * unlimited, and an unexpected call finds no scripted reply, so it
     * fails the test instead of passing silently.
     */
    private static Enforcement enforcement(Metrics metrics) {
        return new Enforcement(new FakeRedisClient(List.of(), Set.of()),
                Clock.systemUTC(), new EnforcementConfig(200_000), metrics, LogCapture.silent());
    }

    @Test
    void forwardedBodyIsByteIdentical() throws Exception {
        // A recorded Claude-Code-shaped request: cache_control breakpoints, nested
        // content blocks, and a field ordering a re-serializer would destroy.
        byte[] recorded = ("""
                {"model":"glm-4.6","stream":false,"max_tokens":64,\
                "metadata":{"user_id":"user_a1_session_b2"},\
                "system":[{"type":"text","text":"You are a coding agent.","cache_control":{"type":"ephemeral"}}],\
                "messages":[{"role":"user","content":[{"type":"text","text":"hello"}]}]}
                """).getBytes(StandardCharsets.UTF_8);
        provider = FakeProvider.startJson(200, "{\"id\":\"msg_1\",\"usage\":{\"input_tokens\":9}}");
        bootGateway(provider);

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .header("content-type", "application/json")
                        .header("anthropic-version", "2023-06-01")
                        .header("anthropic-beta", "context-management-2025-06-27")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(recorded))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, response.statusCode());
        assertArrayEquals(recorded, provider.capturedRequests().get(0).body());
        assertEquals(sha256(recorded), sha256(provider.capturedRequests().get(0).body()));
    }

    @Test
    void swapsAuthorizationAndForwardsAnthropicHeaders() throws Exception {
        byte[] body = "{\"model\":\"glm-4.6\"}".getBytes(StandardCharsets.UTF_8);
        provider = FakeProvider.startJson(200, "{}");
        bootGateway(provider);

        HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .header("anthropic-version", "2023-06-01")
                        .header("anthropic-beta", "context-management-2025-06-27")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        var headers = provider.capturedRequests().get(0).headers();
        // HttpServer's Headers normalizes key case on receipt — look up case-insensitively.
        assertTrue(header(headers, "authorization").contains("Bearer provider-key"));
        assertTrue(header(headers, "anthropic-version").contains("2023-06-01"));
        assertTrue(header(headers, "anthropic-beta").contains("context-management-2025-06-27"));
    }

    @Test
    void missingProviderKeyFailsClosedWith502AndNeverDialsProvider() throws Exception {
        byte[] body = "{\"model\":\"glm-4.6\"}".getBytes(StandardCharsets.UTF_8);
        FakeProvider fake = FakeProvider.startJson(200, "{}");
        bootGatewayWithoutProviders(fake);

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(502, response.statusCode());
        String responseBody = new String(response.body(), StandardCharsets.UTF_8);
        assertTrue(responseBody.contains("\"type\":\"error\""));
        assertTrue(responseBody.contains("no provider is available to serve this model"));
        assertTrue(provider.capturedRequests().isEmpty());
    }

    @Test
    void caseVariantModelForwardsByteIdentical() throws Exception {
        // Clients send the same model in either case; a case-only difference
        // is the same model, so the original bytes go out untouched — a
        // gratuitous canonicalizing rewrite would bust the provider cache
        // prefix on every request from that client.
        byte[] recorded = ("{\"model\":\"GLM-4.6\",\"stream\":false,\"max_tokens\":64,"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]}]}")
                .getBytes(StandardCharsets.UTF_8);
        provider = FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":9}}");
        bootGateway(provider);

        HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(recorded))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertArrayEquals(recorded, provider.capturedRequests().get(0).body());
    }

    @Test
    void aliasedModelForwardsJsonEqualModuloModel() throws Exception {
        // An alias re-addresses the request to its target model: the parsed
        // bodies are identical except the model value, and everything else —
        // ordering, cache_control, unknown fields — survives.
        byte[] recorded = ("{\"model\":\"claude-sonnet-4-6\",\"stream\":false,\"max_tokens\":64,"
                + "\"metadata\":{\"user_id\":\"user_a1_session_b2\"},"
                + "\"system\":[{\"type\":\"text\",\"text\":\"You are a coding agent.\","
                + "\"cache_control\":{\"type\":\"ephemeral\"}}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]}]}")
                .getBytes(StandardCharsets.UTF_8);
        provider = FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":9}}");
        bootGateway(provider);

        HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(recorded))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        byte[] forwarded = provider.capturedRequests().get(0).body();
        com.fasterxml.jackson.databind.JsonNode forwardedJson =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(forwarded);
        assertEquals("glm-4.6", forwardedJson.get("model").asText());
        assertEquals(64, forwardedJson.get("max_tokens").asInt());
        assertEquals("You are a coding agent.",
                forwardedJson.get("system").get(0).get("text").asText());
        assertEquals("ephemeral",
                forwardedJson.get("system").get(0).get("cache_control").get("type").asText());
        // Everything after the model value is byte-identical to the request.
        String originalText = new String(recorded, StandardCharsets.UTF_8);
        String forwardedText = new String(forwarded, StandardCharsets.UTF_8);
        String originalQuoted = "\"model\":\"claude-sonnet-4-6\"";
        String tail = originalText.substring(originalText.indexOf(originalQuoted)
                + originalQuoted.length());
        assertTrue(forwardedText.endsWith(tail));
    }

    private static List<String> header(Map<String, List<String>> headers, String name) {
        return headers.entrySet().stream()
                .filter(e -> e.getKey().equalsIgnoreCase(name))
                .findFirst()
                .map(Map.Entry::getValue)
                .orElse(List.of());
    }

    @Test
    void providerErrorsPassThroughWithStatusAndBody() throws Exception {
        byte[] body = "{\"model\":\"glm-4.6\"}".getBytes(StandardCharsets.UTF_8);
        String providerError = "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"busy\"}}";
        provider = FakeProvider.startJson(529, providerError);
        bootGateway(provider);

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(529, response.statusCode());
        assertArrayEquals(providerError.getBytes(StandardCharsets.UTF_8), response.body());
    }

    @Test
    void rejectsBadKeyWithAnthropicShaped401() throws Exception {
        provider = FakeProvider.startJson(200, "{}");
        bootGateway(provider);

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer wrong")
                        .POST(HttpRequest.BodyPublishers.ofByteArray("{\"model\":\"x\"}".getBytes()))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(401, response.statusCode());
        assertTrue(new String(response.body(), StandardCharsets.UTF_8).contains("authentication_error"));
        assertTrue(provider.capturedRequests().isEmpty());
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
