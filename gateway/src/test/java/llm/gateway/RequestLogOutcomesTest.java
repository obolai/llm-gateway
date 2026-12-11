package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import llm.contract.KeyPolicy;
import llm.contract.UsageEvent;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.EnforcementConfig;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.route.Breakers;
import llm.gateway.testsupport.FakeKeyPolicySource;
import llm.gateway.testsupport.FakeProvider;
import llm.gateway.testsupport.FakeRedisClient;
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
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
    /** A plain provider answer whose usage reads cleanly. */
    private static final String SERVED_BODY = "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12}}";
    /** Long enough that a latency measured across it cannot be mistaken for one measured without it. */
    private static final long SLOW_LOOKUP_MS = 600;
    /** How long a request's handler thread may take to end after writing its line. */
    private static final long HANDLER_EXIT_MS = 5_000;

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
        Breakers breakers = new Breakers(Clock.systemUTC());
        gateway = new HttpGatewayServer(0,
                handler(glmEndpoint, new AnthropicProviderClient(), authSource,
                        new Enforcement(new FakeRedisClient(List.of(), Set.of()), Clock.systemUTC(),
                                new EnforcementConfig(200_000), metrics, LogCapture.silent()), breakers),
                new ModelsHandler(authSource, Fixtures.registry(), LogCapture.silent()),
                new AdminBreakersHandler(breakers, Fixtures.registry(), null, LogCapture.silent()),
                metrics);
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
        // The keys registered here are unlimited, so enforcement is never
        // asked; an unexpected call finds no scripted reply and fails the
        // test rather than pass.
        return handler(glmEndpoint, client, authSource, new Enforcement(new FakeRedisClient(List.of(), Set.of()),
                Clock.systemUTC(), new EnforcementConfig(200_000), metrics, LogCapture.silent()));
    }

    /** As above, with the admission-time enforcement of the test's choosing. */
    private MessagesHandler handler(URI glmEndpoint, ProviderClient client, KeyPolicySource authSource,
                                    Enforcement enforcement) {
        return handler(glmEndpoint, client, authSource, enforcement, new Breakers(Clock.systemUTC()));
    }

    /** As above, over the given breakers — the boot that serves admin routes shares them. */
    private MessagesHandler handler(URI glmEndpoint, ProviderClient client, KeyPolicySource authSource,
                                    Enforcement enforcement, Breakers breakers) {
        return new MessagesHandler(authSource, Fixtures.registry(),
                Fixtures.providers(new ProviderConfig("glm", glmEndpoint, "provider-key")),
                client, breakers, metrics, enforcement, events::add, logs.log());
    }

    /** The two keys this suite's requests authenticate with. */
    private void registerKeys() {
        policies.put(KEY, new KeyPolicy(9, 1, "logging", List.of("*"), 0, 0, 0, false));
        policies.put(NARROW_KEY, new KeyPolicy(10, 1, "narrow", List.of("glm-4.6"), 0, 0, 0, false));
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

    /**
     * The request line a request left, counted once the request is completely
     * over. A duplicate would be written by the same handler thread right
     * behind the first, so the count is taken only after that thread has
     * ended: the server gives each request a thread of its own, which ends as
     * soon as handle() returns, after its last write. Through a stub exchange
     * the handler runs on this very thread, so handle() has already returned
     * or thrown when the count is taken.
     */
    private JsonNode theRequestLine() throws InterruptedException {
        JsonNode line = logs.await("request");
        Thread writer = logs.lastWriter();
        assertNotNull(writer, "a line has been awaited, so a thread wrote it");
        if (writer != Thread.currentThread()) {
            writer.join(HANDLER_EXIT_MS);
            assertFalse(writer.isAlive(), "the request's handler thread never ended: " + logs.raw());
        }
        assertEquals(1, requestLineCount(), "a request leaves exactly one request line: " + logs.raw());
        return line;
    }

    private long requestLineCount() {
        return logs.all().stream().filter(l -> "request".equals(l.path("event").asText())).count();
    }

    /** Sends one request over an emptied capture, so the lines it counts are that request's alone. */
    private Exchanged exchange(String token, String body) throws Exception {
        logs.clear();
        HttpResponse<String> response = post(token, body);
        return new Exchanged(response, theRequestLine());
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
        // and at DEBUG only the per-attempt line before it — a stray warning
        // fails this. Its id is the usage event's id, which joins the two.
        String providerBody = "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12}}";
        boot(FakeProvider.startJson(200, providerBody));

        HttpResponse<String> response = post(KEY, MESSAGES);
        assertEquals(200, response.statusCode());
        JsonNode line = theRequestLine();

        assertEquals(List.of("attempt_finished", "request"),
                logs.all().stream().map(l -> l.path("event").asText()).toList(),
                () -> "the lines of a clean success: " + logs.raw());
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
    void streamingRequestLeavesOneInfoLine() throws Exception {
        // A streamed answer is one request like any other: one INFO line with
        // the stream flag set and every byte the provider sent counted, the SSE
        // framing included. The body is read to its end first, so the copy has
        // run to completion before the line is looked at.
        String[] events = {
            "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":11}}}",
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}",
            "event: message_stop\ndata: {\"type\":\"message_stop\"}"};
        // The provider writes each event followed by one newline.
        long providerBytes = Arrays.stream(events)
                .mapToLong(e -> e.getBytes(StandardCharsets.UTF_8).length + 1).sum();
        boot(FakeProvider.startSse(events));
        String body = "{\"model\":\"glm-5.3\",\"stream\":true,\"messages\":[]}";

        HttpResponse<String> response = post(KEY, body);

        assertEquals(200, response.statusCode());
        assertEquals("text/event-stream", response.headers().firstValue("content-type").orElse(""));
        assertEquals(providerBytes, response.body().length(), "what the client received");
        JsonNode line = theRequestLine();
        assertEquals("INFO", line.path("level").asText(), line.toString());
        assertEquals(200, line.path("status").asInt());
        assertTrue(line.path("stream").asBoolean(false), "stream must be present and true: " + line);
        assertFalse(line.has("reason"), line.toString());
        assertEquals(1, line.path("attempts").asInt());
        assertEquals("home", line.path("routeReason").asText());
        assertEquals(body.length(), line.path("requestBytes").asInt());
        assertEquals(providerBytes, line.path("responseBytes").asLong());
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
        JsonNode line = theRequestLine();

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

        JsonNode line = theRequestLine();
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

        JsonNode line = theRequestLine();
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

        JsonNode line = theRequestLine();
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

        JsonNode line = theRequestLine();
        assertEquals("ERROR", line.path("level").asText(), line.toString());
        assertEquals(500, line.path("status").asInt());
        assertEquals("upstream_status", line.path("reason").asText());
        assertEquals(1, line.path("attempts").asInt());
    }

    @Test
    void providerRedirectPassesThroughWithUpstreamStatus() throws Exception {
        // A 3xx from a provider is not something the gateway acts on: it is the
        // provider's own non-2xx answer, passed through untouched, and the line
        // says where the status came from.
        String providerBody = "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"moved\"}}";
        boot(FakeProvider.startJson(302, providerBody));

        HttpResponse<String> response = post(KEY, MESSAGES);

        assertEquals(302, response.statusCode());
        assertEquals(providerBody, response.body());
        JsonNode line = theRequestLine();
        assertEquals("WARN", line.path("level").asText(), line.toString());
        assertEquals(302, line.path("status").asInt());
        assertEquals("upstream_status", line.path("reason").asText());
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
        JsonNode line = theRequestLine();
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
        JsonNode line = theRequestLine();
        assertEquals("WARN", line.path("level").asText(), line.toString());
        assertEquals(404, line.path("status").asInt());
        assertEquals("client_disconnected", line.path("reason").asText());
        assertEquals("java.io.IOException: client vanished", line.path("detail").asText());
        assertEquals(0, line.path("attempts").asInt());
    }

    @Test
    void aProviderKeyThatCannotBeSentIsA502AndNeverReachesTheLog() throws Exception {
        // Startup refuses such a key; the client is the defence behind it.
        // Configured anyway, the JDK would reject the header with an exception
        // that quotes the key — so the request ends as an ordinary 502.
        String marker = "SENTINEL_PROVIDER_KEY_5c1d";
        provider = FakeProvider.startJson(200, SERVED_BODY);
        metrics = new Metrics();
        registerKeys();
        MessagesHandler handler = new MessagesHandler(policies, Fixtures.registry(),
                Fixtures.providers(new ProviderConfig("glm",
                        provider.baseUri().resolve("/v1/messages"), "sk-" + marker + "\n")),
                new AnthropicProviderClient(), new Breakers(Clock.systemUTC()), metrics,
                new Enforcement(new FakeRedisClient(List.of(), Set.of()), Clock.systemUTC(),
                        new EnforcementConfig(200_000), metrics, LogCapture.silent()),
                events::add, logs.log());
        StubExchange exchange = StubExchange.post(KEY, MESSAGES, null);

        assertDoesNotThrow(() -> handler.handle(exchange),
                () -> "the rejected header escaped the handler; lines so far: " + logs.raw());

        assertEquals(502, exchange.getResponseCode());
        JsonNode line = theRequestLine();
        assertEquals("ERROR", line.path("level").asText(), line.toString());
        assertEquals(502, line.path("status").asInt());
        assertEquals("provider_unreachable", line.path("reason").asText());
        assertEquals("provider request rejected before it was sent", line.path("detail").asText());
        assertFalse(line.has("error"), "nothing is attached that could quote the key: " + line);
        assertTrue(provider.capturedRequests().isEmpty(), "the request must never leave the gateway");
        assertTrue(logs.raw().stream().noneMatch(l -> l.contains(marker)),
                () -> "the provider key reached the log: " + logs.raw());
    }

    @Test
    void aStreamCutMidAnswerLeavesOneWarnLineAndNoUsageWarning() throws Exception {
        // A client that closes mid-stream gets one WARN line under the status
        // already sent, and no usage warning: a cut stream's zeros are
        // expected, because its line already says why.
        String firstEvent = "event: message_start\ndata: {\"type\":\"message_start\","
                + "\"message\":{\"usage\":{\"input_tokens\":11}}}";
        provider = FakeProvider.startSse(firstEvent,
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\","
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}",
                "event: message_stop\ndata: {\"type\":\"message_stop\"}");
        metrics = new Metrics();
        MessagesHandler handler = handler(provider.baseUri().resolve("/v1/messages"),
                new AnthropicProviderClient());
        String body = "{\"model\":\"glm-5.3\",\"stream\":true,\"messages\":[]}";
        // The response stream takes exactly the provider's first event, then dies.
        StubExchange exchange = StubExchange.postCut(KEY, body,
                firstEvent.getBytes(StandardCharsets.UTF_8).length + 1);

        handler.handle(exchange);

        assertEquals(200, exchange.getResponseCode());
        JsonNode line = theRequestLine();
        assertEquals("WARN", line.path("level").asText(), line.toString());
        assertEquals(200, line.path("status").asInt());
        assertEquals("stream_aborted", line.path("reason").asText());
        assertTrue(line.path("stream").asBoolean(false), "stream must be present and true: " + line);
        assertEquals(1, logs.all().stream().filter(l -> "WARN".equals(l.path("level").asText())).count(),
                "exactly one WARN line: " + logs.raw());
        assertTrue(logs.all().stream().noneMatch(l -> "usage_unparseable".equals(l.path("event").asText())),
                "a cut stream's zeros are expected: " + logs.raw());
        assertEquals(1, events.size(), "a cut stream is still metered exactly once");
    }

    @Test
    void aHeaderThatCannotBeForwardedIsRefusedBeforeAnyProviderIsDialled() throws Exception {
        // A forwarded header carrying a byte the HTTP client refuses would end
        // in an exception that quotes it onto its own request line. The request
        // is refused at the boundary: a 400, no provider dialled, no header text.
        String marker = "SENTINEL_HEADER_5c1d";
        MessagesHandler handler = stubHandler(new AnthropicProviderClient());
        StubExchange exchange = StubExchange.post(KEY, MESSAGES, null);
        exchange.getRequestHeaders().add("anthropic-beta", "x" + marker + "\u007Fy");

        handler.handle(exchange);

        assertEquals(400, exchange.getResponseCode());
        JsonNode line = theRequestLine();
        assertEquals("WARN", line.path("level").asText(), line.toString());
        assertEquals(400, line.path("status").asInt());
        assertEquals("invalid_header", line.path("reason").asText());
        // The key was identified before this refusal, so the line says whose
        // request it was.
        assertEquals("9", line.path("keyId").asText(), line.toString());
        assertEquals(0, line.path("attempts").asInt(), line.toString());

        // The enforcement refusals are the same kind of turnaway, one step
        // later in admission — over the key's request rate, or with no budget
        // counter left to consult — and the standing rule holds for them too:
        // nothing was forwarded, so nothing is metered.
        logs.clear();
        FakeKeyPolicySource rpmCapped = new FakeKeyPolicySource();
        rpmCapped.put(KEY, new KeyPolicy(9, 1, "logging", List.of("*"), 0, 5, 0, false));
        MessagesHandler overRate = handler(provider.baseUri().resolve("/v1/messages"),
                new AnthropicProviderClient(), rpmCapped,
                new Enforcement(new FakeRedisClient(List.of(45_000L), Set.of()), Clock.systemUTC(),
                        new EnforcementConfig(200_000), metrics, LogCapture.silent()));
        StubExchange rateRefused = StubExchange.post(KEY, MESSAGES, null);

        overRate.handle(rateRefused);

        assertEquals(429, rateRefused.getResponseCode());
        JsonNode rateLine = theRequestLine();
        assertEquals(429, rateLine.path("status").asInt());
        assertEquals("rate_limited", rateLine.path("reason").asText());

        logs.clear();
        FakeKeyPolicySource budgetCapped = new FakeKeyPolicySource();
        budgetCapped.put(KEY, new KeyPolicy(9, 1, "logging", List.of("*"), 10_000, 0, 0, false));
        MessagesHandler unchecked = handler(provider.baseUri().resolve("/v1/messages"),
                new AnthropicProviderClient(), budgetCapped,
                new Enforcement(new FakeRedisClient(List.of(), Set.of("budget:")), Clock.systemUTC(),
                        new EnforcementConfig(200_000), metrics, LogCapture.silent()));
        StubExchange unavailable = StubExchange.post(KEY, MESSAGES, null);

        unchecked.handle(unavailable);

        assertEquals(503, unavailable.getResponseCode());
        JsonNode unavailableLine = theRequestLine();
        assertEquals(503, unavailableLine.path("status").asInt());
        assertEquals("enforcement_unavailable", unavailableLine.path("reason").asText());

        assertTrue(provider.capturedRequests().isEmpty(), "no provider may be dialled");
        assertTrue(events.isEmpty(), "nothing was forwarded, so nothing is metered");
        assertFalse(metrics.render().lines().anyMatch(l -> l.startsWith("gateway_requests_total")),
                () -> "a refusal must not count as a request: " + metrics.render());
        assertFalse(metrics.render().lines().anyMatch(l -> l.startsWith("gateway_usage_events_total")),
                () -> "a refusal must not emit a usage event: " + metrics.render());
        assertTrue(logs.raw().stream().noneMatch(l -> l.contains(marker)),
                () -> "the header reached the log: " + logs.raw());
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
        JsonNode line = theRequestLine();
        assertEquals("ERROR", line.path("level").asText(), line.toString());
        assertEquals(500, line.path("status").asInt());
        assertEquals("internal_error", line.path("reason").asText());
        assertEquals("java.lang.IllegalStateException: bug", line.path("error").asText());
        assertTrue(line.path("stack").asText().contains("bug"), line.toString());
    }
}
