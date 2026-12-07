package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import llm.contract.KeyPolicy;
import llm.contract.UsageEvent;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.route.Breakers;
import llm.gateway.testsupport.FakeKeyPolicySource;
import llm.gateway.testsupport.FakeProvider;
import llm.gateway.testsupport.Fixtures;
import llm.gateway.testsupport.LogCapture;
import llm.gateway.testsupport.StubExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every request to /v1/messages leaves exactly one request line when it ends,
 * and the line says what happened: a success, each rejection with its reason,
 * a dead or failing provider, a vanished client, an escaping exception.
 */
class RequestLogOutcomesTest {

    private static final String KEY = "sk-llm-log";
    private static final String NARROW_KEY = "sk-llm-narrow";
    private static final String MESSAGES = "{\"model\":\"glm-5.3\",\"messages\":[]}";
    /** Long enough that a latency measured across it cannot be mistaken for one measured without it. */
    private static final long SLOW_LOOKUP_MS = 600;

    private final LogCapture logs = new LogCapture();
    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    // Written on gateway handler threads; read only once the request's line has arrived.
    private final List<UsageEvent> events = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    private Metrics metrics;
    private HttpGatewayServer gateway;
    private FakeProvider provider;

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) {
            gateway.close();
        }
        if (provider != null) {
            provider.close();
        }
    }

    /** Boots a real gateway whose one configured provider is glm at the given endpoint. */
    private void boot(URI glmEndpoint) throws IOException {
        boot(glmEndpoint, policies);
    }

    /** As above, authenticating through the given key source. */
    private void boot(URI glmEndpoint, KeyPolicySource authSource) throws IOException {
        metrics = new Metrics();
        registerKeys();
        gateway = new HttpGatewayServer(0,
                handler(glmEndpoint, new AnthropicProviderClient(), authSource), metrics);
    }

    private void boot(FakeProvider glm) throws IOException {
        provider = glm;
        boot(glm.baseUri().resolve("/v1/messages"));
    }

    /** A handler driven through a stub exchange: no gateway socket northbound. */
    private MessagesHandler stubHandler(ProviderClient client) throws IOException {
        provider = FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12}}");
        metrics = new Metrics();
        return handler(provider.baseUri().resolve("/v1/messages"), client);
    }

    private MessagesHandler handler(URI glmEndpoint, ProviderClient client) {
        registerKeys();
        return handler(glmEndpoint, client, policies);
    }

    private MessagesHandler handler(URI glmEndpoint, ProviderClient client, KeyPolicySource authSource) {
        return new MessagesHandler(authSource, Fixtures.registry(),
                Fixtures.providers(new ProviderConfig("glm", glmEndpoint, "provider-key")),
                client, new Breakers(Clock.systemUTC()), metrics, events::add, logs.log());
    }

    /** The two keys this suite's requests authenticate with. */
    private void registerKeys() {
        policies.put(KEY, new KeyPolicy(9, 1, "logging", List.of("*"), 0, 0, false));
        policies.put(NARROW_KEY, new KeyPolicy(10, 1, "narrow", List.of("glm-4.6"), 0, 0, false));
    }

    private HttpResponse<String> post(String token, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + token)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body.getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** One request's response, with the single line that request left. */
    private record Exchanged(HttpResponse<String> response, JsonNode line) {
    }

    /** Sends one request over an emptied capture, so the line it awaits is that request's alone. */
    private Exchanged exchange(String token, String body) throws Exception {
        logs.clear();
        HttpResponse<String> response = post(token, body);
        return new Exchanged(response, logs.await("request"));
    }

    /** A body stream that never ends: every read hands back a full chunk. */
    private static InputStream endlessBody() {
        return new InputStream() {
            @Override
            public int read() {
                return 'x';
            }

            @Override
            public int read(byte[] buffer, int offset, int length) {
                Arrays.fill(buffer, offset, offset + length, (byte) 'x');
                return length;
            }
        };
    }

    @Test
    void successfulRequestLeavesOneInfoLine() throws Exception {
        // A plain non-streaming request: one INFO line, measured end to end,
        // and nothing else in the capture. Its id is the usage event's id, which
        // is what joins the log to the metered record.
        String providerBody = "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12}}";
        boot(FakeProvider.startJson(200, providerBody));

        HttpResponse<String> response = post(KEY, MESSAGES);
        assertEquals(200, response.statusCode());
        JsonNode line = logs.await("request");

        assertEquals(List.of("request"), logs.all().stream().map(l -> l.path("event").asText()).toList(),
                "a request leaves exactly one line: " + logs.raw());
        assertEquals("INFO", line.path("level").asText(), line.toString());
        assertEquals(200, line.path("status").asInt());
        assertEquals(1, line.path("attempts").asInt());
        assertEquals("glm", line.path("provider").asText());
        assertEquals("home", line.path("routeReason").asText());
        assertFalse(line.path("stream").asBoolean(true), "stream must be present and false: " + line);
        assertFalse(line.has("reason"), line.toString());
        assertTrue(line.path("ttftMs").asLong(-1) >= 0, line.toString());
        assertTrue(line.path("latencyMs").asLong(-1) >= 0, line.toString());
        assertEquals(MESSAGES.length(), line.path("requestBytes").asInt());
        assertEquals(providerBody.length(), line.path("responseBytes").asInt());
        assertEquals("9", line.path("keyId").asText());
        assertEquals("glm-5.3", line.path("model").asText());
        assertTrue(line.path("requestId").asText().matches("req_[0-9a-f]{32}"), line.toString());

        assertEquals(1, events.size());
        assertEquals(line.path("requestId").asText(), events.get(0).requestId(),
                "the usage event and the log line must share the request id");
    }

    @Test
    void theUsageEventIsTimedFromTheForwardAndTheLineFromArrival() throws Exception {
        // Time to first byte and latency in the usage record describe the
        // provider, so they start where the forward starts. A key lookup that
        // takes most of a second is the request line's to report: that one is
        // measured from arrival. The two latencies are compared with each
        // other, so only a merged origin can fail this: a slow forward on a
        // loaded machine makes both grow alike.
        KeyPolicySource slow = token -> {
            try {
                Thread.sleep(SLOW_LOOKUP_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return policies.lookup(token);
        };
        FakeProvider glm = FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":7}}");
        provider = glm;
        boot(glm.baseUri().resolve("/v1/messages"), slow);

        assertEquals(200, post(KEY, MESSAGES).statusCode());
        JsonNode line = logs.await("request");

        assertEquals(1, events.size());
        UsageEvent event = events.get(0);
        long lineLatency = line.path("latencyMs").asLong();
        assertTrue(lineLatency - event.latencyMs() >= SLOW_LOOKUP_MS / 2,
                "the lookup delay belongs to the line, not to the usage event: line " + lineLatency
                        + " ms, usage event " + event.latencyMs() + " ms");
        assertTrue(event.ttftMs() >= 0 && event.ttftMs() <= event.latencyMs(),
                "time to first byte shares the usage event's origin: ttft " + event.ttftMs()
                        + " ms, latency " + event.latencyMs() + " ms");
    }

    @Test
    void unknownKeyLeavesOneWarnLine() throws Exception {
        // Turned away at the door: no key was identified, no model was read and
        // no provider was dialled, yet the request is still accounted for.
        boot(FakeProvider.startJson(200, "{}"));

        Exchanged unknown = exchange("sk-llm-unknown", MESSAGES);

        assertEquals(401, unknown.response().statusCode());
        JsonNode line = unknown.line();
        assertEquals("WARN", line.path("level").asText(), line.toString());
        assertEquals(401, line.path("status").asInt());
        assertEquals("unknown_key", line.path("reason").asText());
        assertFalse(line.has("keyId"), line.toString());
        assertFalse(line.has("model"), line.toString());
        assertEquals(0, line.path("attempts").asInt());
    }

    @Test
    void eachRejectionCarriesItsReason() throws Exception {
        // Every early exit names why it refused. The one that is the gateway's
        // own doing — a model whose provider nobody configured — is an ERROR and
        // names the provider on the line, where the client's body does not.
        boot(FakeProvider.startJson(200, "{}"));

        Exchanged duplicate = exchange(KEY, "{\"model\":\"glm-5.3\",\"model\":\"glm-4.6\",\"messages\":[]}");
        assertEquals(400, duplicate.response().statusCode());
        assertEquals("WARN", duplicate.line().path("level").asText());
        assertEquals("duplicate_model_field", duplicate.line().path("reason").asText());

        Exchanged modelless = exchange(KEY, "{\"messages\":[]}");
        assertEquals(400, modelless.response().statusCode());
        assertEquals("model_field_missing", modelless.line().path("reason").asText());

        Exchanged unregistered = exchange(KEY, "{\"model\":\"no-such-model\",\"messages\":[]}");
        assertEquals(404, unregistered.response().statusCode());
        assertEquals("unknown_model", unregistered.line().path("reason").asText());

        // This key may only serve glm-4.6, so deepseek-v4-pro is refused for it.
        Exchanged disallowed = exchange(NARROW_KEY, "{\"model\":\"deepseek-v4-pro\",\"messages\":[]}");
        assertEquals(403, disallowed.response().statusCode());
        assertEquals("model_not_allowed", disallowed.line().path("reason").asText());

        // Only glm is configured, so a deepseek model has nowhere to go.
        Exchanged refused = exchange(KEY, "{\"model\":\"deepseek-v4-pro\",\"messages\":[]}");
        assertEquals(502, refused.response().statusCode());
        JsonNode line = refused.line();
        assertEquals("ERROR", line.path("level").asText());
        assertEquals("route_refused", line.path("reason").asText());
        assertEquals("provider not configured: deepseek", line.path("detail").asText());
        assertFalse(line.has("error"), "a refusal is an expected answer, not a stack trace: " + line);

        assertTrue(provider.capturedRequests().isEmpty(), "no rejection may dial a provider");
    }

    @Test
    void oversizedBodyLeavesOneWarnLine() throws Exception {
        // Driven through a stub whose body stream never ends: more bytes than the
        // cap arrive and none are kept, so there is no byte count to report.
        MessagesHandler handler = stubHandler(new AnthropicProviderClient());

        handler.handle(StubExchange.withBody(KEY, endlessBody(), null));

        JsonNode line = logs.await("request");
        assertEquals("WARN", line.path("level").asText(), line.toString());
        assertEquals(413, line.path("status").asInt());
        assertEquals("body_too_large", line.path("reason").asText());
        assertFalse(line.has("requestBytes"), line.toString());
    }

    @Test
    void unreadableBodyLeavesOneWarnLine() throws Exception {
        // The body stream dies on its first read: the request is refused as
        // unreadable before a single byte of it was parsed.
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };
        MessagesHandler handler = stubHandler(new AnthropicProviderClient());

        handler.handle(StubExchange.withBody(KEY, broken, null));

        JsonNode line = logs.await("request");
        assertEquals("WARN", line.path("level").asText(), line.toString());
        assertEquals(400, line.path("status").asInt());
        assertEquals("unreadable_body", line.path("reason").asText());
    }

    @Test
    void providerOutageLeavesAnErrorLineNamingTheLastHop() throws Exception {
        // A provider that existed just long enough to hand out a port, then
        // died: connect is refused, so nobody answered. The line names the hop
        // that was tried and the connection failure that ended the request.
        FakeProvider dead = FakeProvider.startJson(200, "{}");
        URI endpoint = dead.baseUri().resolve("/v1/messages");
        dead.close();
        provider = dead;
        boot(endpoint);

        assertEquals(502, post(KEY, MESSAGES).statusCode());

        JsonNode line = logs.await("request");
        assertEquals("ERROR", line.path("level").asText(), line.toString());
        assertEquals(502, line.path("status").asInt());
        assertEquals("provider_unreachable", line.path("reason").asText());
        assertEquals(1, line.path("attempts").asInt());
        assertEquals("glm", line.path("provider").asText());
        assertTrue(line.path("detail").asText().startsWith("provider unreachable"), line.toString());
    }

    @Test
    void providerErrorPassesThroughWithUpstreamStatus() throws Exception {
        // One hop, and it answered 500: there is nowhere to fail over to, so the
        // provider's own status is final and the line says where it came from.
        boot(FakeProvider.startJson(500,
                "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"boom\"}}"));

        assertEquals(500, post(KEY, MESSAGES).statusCode());

        JsonNode line = logs.await("request");
        assertEquals("ERROR", line.path("level").asText(), line.toString());
        assertEquals(500, line.path("status").asInt());
        assertEquals("upstream_status", line.path("reason").asText());
        assertEquals(1, line.path("attempts").asInt());
    }

    @Test
    void clientVanishingBeforeTheStatusLineLeavesAWarnLine() throws Exception {
        // The provider answered but the client was already gone, so the status
        // line cannot be written. The line reports the status that was meant and
        // why the request stopped; the original IOException leaves the handler.
        MessagesHandler handler = stubHandler(new AnthropicProviderClient());

        IOException vanished = assertThrows(IOException.class, () -> handler.handle(
                StubExchange.post(KEY, MESSAGES, "client vanished")));

        assertEquals("client vanished", vanished.getMessage());
        JsonNode line = logs.await("request");
        assertEquals("WARN", line.path("level").asText(), line.toString());
        assertEquals(200, line.path("status").asInt());
        assertEquals("client_disconnected", line.path("reason").asText());
        assertEquals(1, line.path("attempts").asInt());
        assertEquals("glm", line.path("provider").asText());
    }

    @Test
    void clientVanishingDuringARejectionLeavesAWarnLine() throws Exception {
        // The rejection's own answer could not be written. The line still says
        // which status was being sent and why the request stopped, and the
        // original IOException leaves the handler.
        MessagesHandler handler = stubHandler(new AnthropicProviderClient());

        IOException vanished = assertThrows(IOException.class, () -> handler.handle(StubExchange.post(
                KEY, "{\"model\":\"no-such-model\",\"messages\":[]}", "client vanished")));

        assertEquals("client vanished", vanished.getMessage());
        JsonNode line = logs.await("request");
        assertEquals("WARN", line.path("level").asText(), line.toString());
        assertEquals(404, line.path("status").asInt());
        assertEquals("client_disconnected", line.path("reason").asText());
        assertEquals("java.io.IOException: client vanished", line.path("detail").asText());
        assertEquals(0, line.path("attempts").asInt());
    }

    @Test
    void uncaughtExceptionLeavesAnErrorLineWithStack() throws Exception {
        // A bug in the provider call escapes the handler as itself, and the
        // request has still left a line carrying the exception and its stack.
        ProviderClient bug = (endpoint, body, headers) -> {
            throw new IllegalStateException("bug");
        };
        MessagesHandler handler = stubHandler(bug);

        IllegalStateException escaped = assertThrows(IllegalStateException.class,
                () -> handler.handle(StubExchange.post(KEY, MESSAGES, null)));

        assertEquals("bug", escaped.getMessage());
        JsonNode line = logs.await("request");
        assertEquals("ERROR", line.path("level").asText(), line.toString());
        assertEquals(500, line.path("status").asInt());
        assertEquals("internal_error", line.path("reason").asText());
        assertEquals("java.lang.IllegalStateException: bug", line.path("error").asText());
        assertTrue(line.path("stack").asText().contains("bug"), line.toString());
    }
}
