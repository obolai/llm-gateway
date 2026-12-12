package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import llm.contract.KeyPolicy;
import llm.gateway.body.DebugBodies;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The opt-in body debugger: with the flag on, one served request leaves
 * exactly one DEBUG line carrying its request body and one carrying its
 * response body — the accumulated frames when the answer streams — each
 * capped at 64 KiB by a marker naming the full size, both carrying the
 * requestId. With the flag off, no such line exists; and headers never ride
 * a line in either mode, because headers are where keys live.
 */
class MessagesHandlerDebugBodiesTest {

    private static final String KEY = "sk-llm-debug";
    private static final String SERVED = "{\"usage\":{\"input_tokens\":7,\"output_tokens\":3}}";
    private static final int CAP = DebugBodies.MAX_BODY_BYTES;

    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    private final LogCapture logs = new LogCapture();
    private final HttpClient http = HttpClient.newHttpClient();

    private HttpGatewayServer gateway;
    private FakeProvider glm;

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) gateway.close();
        if (glm != null) glm.close();
    }

    /** Boots one provider behind the gateway, body debugging on or off as given. */
    private void boot(DebugBodies debug, FakeProvider provider, String providerKey) throws IOException {
        glm = provider;
        policies.put(KEY, new KeyPolicy(9, 1, "debug", List.of("*"), 0, 0, 0, false));
        Metrics metrics = new Metrics();
        // The key is unlimited, so enforcement is never asked; an unexpected
        // call finds no scripted reply and fails the test rather than pass.
        Enforcement neverAsked = new Enforcement(new FakeRedisClient(List.of(), Set.of()),
                Clock.systemUTC(), new EnforcementConfig(200_000), metrics, LogCapture.silent());
        Breakers breakers = new Breakers(Clock.systemUTC());
        gateway = new HttpGatewayServer(0, new MessagesHandler(policies, Fixtures.registry(),
                Fixtures.providers(new ProviderConfig("glm", provider.baseUri().resolve("/v1/messages"),
                        providerKey)),
                new AnthropicProviderClient(), breakers, metrics,
                neverAsked, event -> { }, debug, logs.log()),
                new ModelsHandler(policies, Fixtures.registry(), logs.log()),
                new AdminBreakersHandler(breakers, Fixtures.registry(), null, LogCapture.silent()),
                metrics);
    }

    private HttpResponse<byte[]> post(String bodyJson) throws Exception {
        return send(KEY, bodyJson, null);
    }

    private HttpResponse<byte[]> send(String token, String bodyJson, String xApiKey) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                .header("authorization", "Bearer " + token)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bodyJson.getBytes(StandardCharsets.UTF_8)));
        if (xApiKey != null) {
            request.header("x-api-key", xApiKey);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void aServedRequestLeavesExactlyOneDebugLinePerBody() throws Exception {
        boot(new DebugBodies(true), FakeProvider.startJson(200, SERVED), "provider-key");
        String body = "{\"model\":\"glm-5.3\",\"messages\":[],\"system\":[{\"cache_control\":"
                + "{\"type\":\"ephemeral\"},\"text\":\"cache me\"}]}";

        HttpResponse<byte[]> served = post(body);

        assertEquals(200, served.statusCode());
        JsonNode request = logs.await("request");
        JsonNode requestBody = logs.await("debug_request_body");
        JsonNode responseBody = logs.await("debug_response_body");
        assertEquals(body, requestBody.path("body").asText(), requestBody.toString());
        assertEquals(SERVED, responseBody.path("body").asText(), responseBody.toString());
        assertEquals(body.getBytes(StandardCharsets.UTF_8).length, requestBody.path("bytes").asLong());
        assertEquals(SERVED.getBytes(StandardCharsets.UTF_8).length, responseBody.path("bytes").asLong());
        assertEquals(request.path("requestId").asText(), requestBody.path("requestId").asText());
        assertEquals(request.path("requestId").asText(), responseBody.path("requestId").asText());
    }

    @Test
    void aStreamedAnswerLogsItsAccumulatedFrames() throws Exception {
        String first = "event: message_start\ndata: {\"type\":\"message_start\","
                + "\"message\":{\"usage\":{\"input_tokens\":1200}}}\n";
        String last = "event: message_stop\ndata: {\"type\":\"message_stop\"}\n";
        // The fake writes one newline of its own after each frame, so the
        // bytes that passed the copy are the frames exactly as scripted.
        String passed = first + "\n" + last + "\n";
        boot(new DebugBodies(true), FakeProvider.startSse(first, last), "provider-key");

        HttpResponse<byte[]> served = post("{\"model\":\"glm-5.3\",\"stream\":true,\"messages\":[]}");

        assertEquals(200, served.statusCode());
        JsonNode responseBody = logs.await("debug_response_body");
        assertEquals(passed, responseBody.path("body").asText(), responseBody.toString());
        assertEquals(passed.getBytes(StandardCharsets.UTF_8).length, responseBody.path("bytes").asLong());
    }

    @Test
    void anOversizedBodyIsLoggedCappedWithAMarkerNamingTheFullSize() throws Exception {
        // Both directions oversized in one request: the client's body past the
        // cap and the provider's answer past it. Each line keeps 64 KiB of
        // text and names the truncation and the whole size — in the marker and
        // in the bytes field — so the reader knows what is missing.
        String requestJson = "{\"model\":\"glm-5.3\",\"messages\":[],\"pad\":\""
                + "x".repeat(70_000) + "\"}";
        String responseJson = "{\"usage\":{\"input_tokens\":7},\"pad\":\"" + "y".repeat(70_000) + "\"}";
        boot(new DebugBodies(true), FakeProvider.startJson(200, responseJson), "provider-key");

        HttpResponse<byte[]> served = post(requestJson);

        assertEquals(200, served.statusCode());
        long requestBytes = requestJson.getBytes(StandardCharsets.UTF_8).length;
        JsonNode requestBody = logs.await("debug_request_body");
        String requestText = requestBody.path("body").asText();
        assertEquals(requestBytes, requestBody.path("bytes").asLong());
        assertTrue(requestText.endsWith("\n[truncated: first " + CAP + " of " + requestBytes + " bytes]"),
                () -> "no marker naming the full size: " + requestText.substring(requestText.length() - 200));
        assertTrue(requestText.startsWith(new String(
                requestJson.getBytes(StandardCharsets.UTF_8), 0, CAP, StandardCharsets.UTF_8)),
                "the kept text is not the body's first bytes");
        assertFalse(requestText.contains("x".repeat(70_000)), "the uncapped tail reached the line");

        long responseBytes = responseJson.getBytes(StandardCharsets.UTF_8).length;
        JsonNode responseBody = logs.await("debug_response_body");
        String responseText = responseBody.path("body").asText();
        assertEquals(responseBytes, responseBody.path("bytes").asLong());
        assertTrue(responseText.endsWith("\n[truncated: first " + CAP + " of " + responseBytes + " bytes]"),
                () -> "no marker naming the full size: "
                        + responseText.substring(responseText.length() - 200));
        assertFalse(responseText.contains("y".repeat(70_000)), "the uncapped tail reached the line");
    }

    @Test
    void withTheFlagOffNoDebugLineIsEverWritten() throws Exception {
        boot(new DebugBodies(false), FakeProvider.startJson(200, SERVED), "provider-key");

        HttpResponse<byte[]> served = post("{\"model\":\"glm-5.3\",\"messages\":[]}");

        assertEquals(200, served.statusCode());
        logs.await("request");
        assertTrue(logs.all().stream().noneMatch(line -> Set.of("debug_request_body", "debug_response_body")
                        .contains(line.path("event").asText())),
                () -> "a debug body line exists with the flag off: " + logs.raw());
    }

    @Test
    void aConfiguredCapTruncatesAtTheConfiguredBound() throws Exception {
        boot(new DebugBodies(true, 256), FakeProvider.startJson(200,
                "{\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}"), "provider-key");
        post("{\"model\":\"glm-5.3\",\"messages\":[{\"role\":\"user\",\"content\":\""
             + "x".repeat(512) + "\"}]}");
        JsonNode line = logs.await("debug_request_body");
        assertTrue(line.path("body").asText().contains("[truncated: first 256 of "),
                line.path("body").asText());
        assertTrue(line.path("bytes").asLong() > 256,
                "the pin's body must actually exceed the configured cap");
    }

    @Test
    void headerContentNeverReachesALineEvenWithBodiesOn() throws Exception {
        // Bodies on is the sanctioned exposure; headers are not part of it.
        // Each key-carrying header is planted under a marker and searched for
        // across every line of the request, while a marker in the body proves
        // the debug line really carried body text — the check is not vacuous.
        String token = "sk-SENTINEL_TOKEN_9f3a";
        policies.put(token, new KeyPolicy(9, 1, "debug", List.of("*"), 0, 0, 0, false));
        boot(new DebugBodies(true), FakeProvider.startJson(200, SERVED), "SENTINEL_PROVIDER_KEY_9f3a");

        String body = "{\"model\":\"glm-5.3\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"SENTINEL_BODY_9f3a\"}]}";
        HttpResponse<byte[]> served = send(token, body, "SENTINEL_XAPI_9f3a");

        assertEquals(200, served.statusCode());
        JsonNode requestBody = logs.await("debug_request_body");
        assertTrue(requestBody.path("body").asText().contains("SENTINEL_BODY_9f3a"),
                "not vacuous: the debug line carries the body text");
        logs.await("request");
        assertTrue(logs.raw().stream().noneMatch(line -> line.contains("SENTINEL_TOKEN_9f3a")
                        || line.contains("SENTINEL_XAPI_9f3a") || line.contains("SENTINEL_PROVIDER_KEY_9f3a")),
                () -> "a header's content reached a line: " + logs.raw());
    }
}
