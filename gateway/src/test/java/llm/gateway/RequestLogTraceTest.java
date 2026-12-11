package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import llm.contract.KeyPolicy;
import llm.contract.UsageEvent;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.auth.PolicyLookupException;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.EnforcementConfig;
import llm.gateway.errors.AnthropicErrors;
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
import llm.log.Log;
import llm.log.LogLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lines that explain what the request line alone cannot: which hop failed
 * on the way to a failover, when a circuit opened and closed, a response whose
 * usage could not be read, a key store that could not be asked. Every one of
 * them carries its request's id, and none of them carries anything from the
 * request itself.
 */
class RequestLogTraceTest {

    private static final String KEY = "sk-llm-trace";
    private static final String MESSAGES = "{\"model\":\"glm-5.3\",\"messages\":[]}";
    private static final String GLM_ERROR =
            "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"glm busy\"}}";
    private static final String SERVED = "{\"usage\":{\"input_tokens\":7,\"output_tokens\":3}}";
    /** How long a request's handler thread may take to end after writing its line. */
    private static final long HANDLER_EXIT_MS = 5_000;

    private final LogCapture logs = new LogCapture();
    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    private final HttpClient http = HttpClient.newHttpClient();
    // Written on gateway handler threads; read only once the request's line has arrived.
    private final List<UsageEvent> events = new CopyOnWriteArrayList<>();
    // A test may boot more than one gateway, because a fake serves one fixed answer.
    private final List<HttpGatewayServer> gateways = new CopyOnWriteArrayList<>();
    private final List<FakeProvider> fakes = new CopyOnWriteArrayList<>();

    @BeforeEach
    void registerKey() {
        policies.put(KEY, new KeyPolicy(9, 1, "trace", List.of("*"), 0, 0, 0, false));
    }

    @AfterEach
    void stop() {
        gateways.forEach(HttpGatewayServer::close);
        fakes.forEach(FakeProvider::close);
    }

    /** Boots a real gateway over these providers, on fresh breakers, through the capture's DEBUG logger. */
    private void boot(ProviderConfig... providers) throws IOException {
        boot(new Breakers(Clock.systemUTC()), policies, logs.log(), providers);
    }

    /** As above, over the given breakers, key source and logger: every line goes through that logger. */
    private void boot(Breakers breakers, KeyPolicySource authSource, Log log, ProviderConfig... providers)
            throws IOException {
        Metrics metrics = new Metrics();
        // The keys this suite registers are unlimited, so enforcement is
        // never asked; an unexpected call finds no scripted reply and fails
        // the test rather than pass.
        Enforcement neverAsked = new Enforcement(new FakeRedisClient(List.of(), Set.of()),
                Clock.systemUTC(), new EnforcementConfig(200_000), metrics, LogCapture.silent());
        gateways.add(new HttpGatewayServer(0, new MessagesHandler(authSource, Fixtures.registry(),
                Fixtures.providers(providers), new AnthropicProviderClient(), breakers, metrics,
                neverAsked, events::add, log),
                new ModelsHandler(authSource, Fixtures.registry(), log),
                new AdminBreakersHandler(breakers, Fixtures.registry(), null, LogCapture.silent()),
                metrics));
    }

    /** A fake provider answering every request with one fixed status and JSON body; closed with the test. */
    private FakeProvider fake(int status, String body) {
        FakeProvider fake = FakeProvider.startJson(status, body);
        fakes.add(fake);
        return fake;
    }

    /** glm's routing config over a fake, keyed with a provider key of its own. */
    private ProviderConfig glm(int status, String body) {
        return config(fake(status, body), "glm", "glm-key");
    }

    /** deepseek's routing config over a fake — glm-5.3's failover pair in the registry. */
    private ProviderConfig deepseek(int status, String body) {
        return config(fake(status, body), "deepseek", "deepseek-key");
    }

    private static ProviderConfig config(FakeProvider fake, String name, String apiKey) {
        return new ProviderConfig(name, fake.baseUri().resolve("/v1/messages"), apiKey);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(gateways.getLast().baseUrl() + path))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String token, String body) throws Exception {
        return send(token, body, HttpResponse.BodyHandlers.ofString());
    }

    private <T> HttpResponse<T> send(String token, String body, HttpResponse.BodyHandler<T> handler)
            throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(gateways.getLast().baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + token)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body.getBytes(StandardCharsets.UTF_8)))
                        .build(),
                handler);
    }

    /** One request's response, with the single line that request left. */
    private record Exchanged(HttpResponse<String> response, JsonNode line) {
    }

    /** Sends one request over an emptied capture, so the lines it counts are that request's alone. */
    private Exchanged exchange(String token, String body) throws Exception {
        logs.clear();
        return new Exchanged(post(token, body), theRequestLine());
    }

    /** The request line of the request just sent — the only one it left. */
    private JsonNode theRequestLine() throws InterruptedException {
        settle(1);
        List<JsonNode> requests = withEvent("request");
        assertEquals(1, requests.size(), "a request leaves exactly one request line: " + logs.raw());
        return requests.get(0);
    }

    /**
     * Waits until the given number of requests has left its line, then for the
     * thread that wrote the latest line to end. The server gives each request
     * a thread of its own, and the request line is a handler thread's last
     * write, so once that thread has ended every line of the request is in
     * the capture and can be counted exactly.
     */
    private void settle(int requests) throws InterruptedException {
        logs.awaitCount("request", requests);
        Thread writer = logs.lastWriter();
        assertNotNull(writer, "a line has been awaited, so a thread wrote it");
        if (writer != Thread.currentThread()) {
            writer.join(HANDLER_EXIT_MS);
            assertFalse(writer.isAlive(), "the request's handler thread never ended: " + logs.raw());
        }
    }

    private List<JsonNode> withEvent(String event) {
        return logs.all().stream().filter(line -> event.equals(line.path("event").asText())).toList();
    }

    /** The only line with this event id. */
    private JsonNode theOnly(String event) {
        List<JsonNode> lines = withEvent(event);
        assertEquals(1, lines.size(), "expected exactly one '" + event + "' line: " + logs.raw());
        return lines.get(0);
    }

    /**
     * Waits for a request line among raw lines written from a handler thread.
     * That line is the thread's last write, so whatever the request had to say
     * is in the list by then.
     */
    private static void awaitRequestLine(List<String> raw) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (raw.stream().noneMatch(line -> line.contains("\"event\":\"request\""))
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(raw.isEmpty(), "no request line within 5s");
    }

    @Test
    void failoverExplainsItself() throws Exception {
        // A failed-over request's own line only says deepseek served it. The
        // line that explains why is the hop moved past — glm, asked for glm-5.3,
        // answering 500 on attempt one — and it carries the same request id.
        boot(glm(500, GLM_ERROR), deepseek(200, SERVED));

        Exchanged served = exchange(KEY, MESSAGES);

        assertEquals(200, served.response().statusCode());
        JsonNode failed = theOnly("attempt_failed");
        assertEquals("WARN", failed.path("level").asText(), failed.toString());
        assertEquals("glm", failed.path("provider").asText());
        assertEquals("glm-5.3", failed.path("providerModel").asText());
        assertEquals(500, failed.path("upstreamStatus").asInt());
        assertEquals(1, failed.path("attempt").asInt());
        assertFalse(failed.has("error"), "a status was answered, so there is no exception: " + failed);
        JsonNode line = served.line();
        assertEquals("failover", line.path("routeReason").asText());
        assertEquals(2, line.path("attempts").asInt());
        assertEquals("deepseek", line.path("provider").asText());
        assertEquals(200, line.path("status").asInt());
        assertEquals(line.path("requestId").asText(), failed.path("requestId").asText());
    }

    @Test
    void connectionFailureOnTheFirstHopIsAnAttemptFailed() throws Exception {
        // A closed port: the dial itself fails, so there is no status to report,
        // only the failure — as a class-and-message string, never an attached
        // exception, so a routine failover drags no stack trace into the log.
        FakeProvider dead = fake(200, SERVED);
        boot(config(dead, "glm", "glm-key"), deepseek(200, SERVED));
        dead.close();

        Exchanged served = exchange(KEY, MESSAGES);

        assertEquals(200, served.response().statusCode());
        JsonNode failed = theOnly("attempt_failed");
        assertEquals("WARN", failed.path("level").asText(), failed.toString());
        assertEquals("glm", failed.path("provider").asText());
        assertEquals(1, failed.path("attempt").asInt());
        assertTrue(failed.path("error").asText().startsWith(
                "llm.gateway.proxy.ProviderUnavailableException: provider unreachable"), failed.toString());
        assertFalse(failed.has("upstreamStatus"), failed.toString());
        assertEquals(2, served.line().path("attempts").asInt());
    }

    @Test
    void theFifthFailureOpensTheCircuitOnce() throws Exception {
        // glm always answers 500. Each of the first five requests fails over and
        // says so; the fifth failure opens the circuit and is announced once —
        // an open breaker does not announce itself again. The sixth never dials glm.
        FakeProvider glmFake = fake(500, GLM_ERROR);
        boot(config(glmFake, "glm", "glm-key"), deepseek(200, SERVED));

        for (int i = 1; i <= 6; i++) {
            assertEquals(200, post(KEY, MESSAGES).statusCode(), "request " + i);
            settle(i);
        }

        List<JsonNode> requests = withEvent("request");
        assertEquals(6, requests.size());
        assertEquals(5, withEvent("attempt_failed").size(), logs.raw().toString());
        JsonNode opened = theOnly("circuit_open");
        assertEquals("WARN", opened.path("level").asText(), opened.toString());
        assertEquals("glm", opened.path("provider").asText());
        assertEquals(requests.get(4).path("requestId").asText(), opened.path("requestId").asText(),
                "the fifth request's failure is the one that opened the circuit");
        assertEquals(5, glmFake.capturedRequests().size(), "an open circuit stops dialling glm");
        assertEquals(1, requests.get(5).path("attempts").asInt());
        assertEquals("failover", requests.get(5).path("routeReason").asText());
    }

    @Test
    void aFailedProbeReopensAndThreeSuccessesClose() throws Exception {
        // A hand-tripped circuit admits a probe once its window elapses. A failed
        // probe re-opens it (announced again — a new transition); a successful
        // one is only evidence — its own probe_result line, streak n of 3 — and
        // only the third inside the recovery window closes. One fake serves one
        // answer, so each is its own gateway — same clock, same breakers.
        MutableClock clock = new MutableClock(Instant.parse("2026-12-07T10:00:00Z"));
        Breakers breakers = new Breakers(clock);
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD; i++) {
            breakers.forProvider("glm").recordFailure();
        }

        clock.advance(Duration.ofSeconds(31));
        boot(breakers, policies, logs.log(), glm(500, GLM_ERROR));
        assertEquals(500, post(KEY, MESSAGES).statusCode());
        settle(1);
        JsonNode reopened = theOnly("circuit_open");
        JsonNode failedProbe = withEvent("request").get(0);
        JsonNode failedResult = theOnly("probe_result");

        assertEquals("failure", failedResult.path("outcome").asText());
        assertEquals(0, failedResult.path("streak").asInt());
        assertEquals(failedProbe.path("requestId").asText(), reopened.path("requestId").asText());
        assertEquals(failedProbe.path("requestId").asText(), failedResult.path("requestId").asText());
        assertEquals(500, failedProbe.path("status").asInt());
        assertEquals("home", failedProbe.path("routeReason").asText(), "the probe still goes home");

        for (int streak = 1; streak <= CircuitBreaker.RECOVERY_PROBES; streak++) {
            clock.advance(Duration.ofSeconds(31));
            boot(breakers, policies, logs.log(), glm(200, SERVED));
            assertEquals(200, post(KEY, MESSAGES).statusCode());
            settle(1 + streak);
            JsonNode result = withEvent("probe_result").getLast();
            assertEquals("success", result.path("outcome").asText());
            assertEquals(streak, result.path("streak").asInt(), "probe " + streak);
            assertEquals(CircuitBreaker.RECOVERY_PROBES, result.path("needed").asInt());
            if (streak < CircuitBreaker.RECOVERY_PROBES) {
                assertTrue(withEvent("circuit_close").isEmpty(),
                        "one or two successes are not recovery evidence: " + logs.raw());
            }
        }

        JsonNode closed = theOnly("circuit_close");
        List<JsonNode> requests = withEvent("request");
        assertEquals(CircuitBreaker.RECOVERY_PROBES + 1, requests.size());
        assertEquals("INFO", closed.path("level").asText(), closed.toString());
        assertEquals("glm", closed.path("provider").asText());
        assertEquals(requests.getLast().path("requestId").asText(), closed.path("requestId").asText());
        assertEquals("closed", breakers.forProvider("glm").state());
    }

    @Test
    void usageTheParserCannotReadIsLogged() throws Exception {
        // A complete 200 whose body carries no usage: metered as zeros, while the
        // request line reads as a clean success. This WARN, naming the provider
        // that answered, is the only trace of the under-metering.
        boot(glm(200, "{}"));

        Exchanged served = exchange(KEY, MESSAGES);

        assertEquals(200, served.response().statusCode());
        JsonNode unreadable = theOnly("usage_unparseable");
        assertEquals("WARN", unreadable.path("level").asText(), unreadable.toString());
        assertEquals("glm", unreadable.path("provider").asText());
        assertEquals(served.line().path("requestId").asText(), unreadable.path("requestId").asText());
        assertEquals("INFO", served.line().path("level").asText(), served.line().toString());
        assertEquals(200, served.line().path("status").asInt());
        assertFalse(served.line().has("reason"), served.line().toString());

        assertEquals(1, events.size());
        UsageEvent event = events.get(0);
        assertEquals(0L, event.inputTokens());
        assertEquals(0L, event.outputTokens());
        assertEquals(0L, event.cacheCreationTokens());
        assertEquals(0L, event.cacheReadTokens());
    }

    @Test
    void nothingFromTheRequestReachesTheLog() throws Exception {
        // Each secret the request carries — body text, metadata, bearer token,
        // swapped-in provider key — is planted under a marker and searched for at
        // DEBUG. The provider is checked to have received them: not vacuous.
        String token = "sk-SENTINEL_TOKEN_9f3a";
        policies.put(token, new KeyPolicy(9, 1, "trace", List.of("*"), 0, 0, 0, false));
        FakeProvider glmFake = fake(200, SERVED);
        boot(config(glmFake, "glm", "SENTINEL_PROVIDER_KEY"));
        String body = "{\"model\":\"glm-5.3\",\"messages\":[{\"role\":\"user\",\"content\":\"SENTINEL_BODY_9f3a\"}],"
                + "\"metadata\":{\"user_id\":\"SENTINEL_META_9f3a\"}}";

        Exchanged ok = exchange(token, body);

        assertEquals(200, ok.response().statusCode());
        assertEquals("9", ok.line().path("keyId").asText(), ok.line().toString());
        String forwarded = new String(glmFake.capturedRequests().getFirst().body(), StandardCharsets.UTF_8);
        assertTrue(forwarded.contains("SENTINEL_BODY_9f3a") && forwarded.contains("SENTINEL_META_9f3a"),
                "the markers really travelled: " + forwarded);
        assertEquals("Bearer SENTINEL_PROVIDER_KEY",
                glmFake.capturedRequests().getFirst().headers().get("Authorization").getFirst());
        assertNoMarker();

        // The same token once the key is gone: refused, and still never named.
        policies.remove(token);
        Exchanged unknown = exchange(token, MESSAGES);

        assertEquals(401, unknown.response().statusCode());
        assertEquals("unknown_key", unknown.line().path("reason").asText());
        assertNoMarker();
    }

    /** Every captured line, raw, searched for each planted marker. */
    private void assertNoMarker() {
        for (String marker : List.of("SENTINEL_BODY_9f3a", "SENTINEL_META_9f3a", "SENTINEL_TOKEN_9f3a",
                "SENTINEL_PROVIDER_KEY")) {
            assertTrue(logs.raw().stream().noneMatch(line -> line.contains(marker)),
                    () -> marker + " reached the log: " + logs.raw());
        }
    }

    @Test
    void debugAddsOneLinePerAttempt() throws Exception {
        // At DEBUG every provider attempt leaves a line with how long it took —
        // the per-attempt detail an operator opts into. At INFO the same
        // failover leaves no such line: it is not written at all.
        boot(glm(500, GLM_ERROR), deepseek(200, SERVED));

        assertEquals(200, post(KEY, MESSAGES).statusCode());
        settle(1);
        List<JsonNode> finished = withEvent("attempt_finished");
        assertEquals(2, finished.size(), logs.raw().toString());
        assertEquals("DEBUG", finished.get(0).path("level").asText(), finished.get(0).toString());
        assertEquals("glm", finished.get(0).path("provider").asText());
        assertEquals("glm-5.3", finished.get(0).path("providerModel").asText());
        assertEquals(500, finished.get(0).path("status").asInt());
        assertEquals(1, finished.get(0).path("attempt").asInt());
        assertTrue(finished.get(0).path("attemptMs").asLong(-1) >= 0, finished.get(0).toString());
        assertEquals("deepseek", finished.get(1).path("provider").asText());
        assertEquals("deepseek-v4-pro", finished.get(1).path("providerModel").asText());
        assertEquals(200, finished.get(1).path("status").asInt());
        assertEquals(2, finished.get(1).path("attempt").asInt());
        assertTrue(finished.get(1).path("attemptMs").asLong(-1) >= 0, finished.get(1).toString());

        List<String> atInfo = new CopyOnWriteArrayList<>();
        boot(new Breakers(Clock.systemUTC()), policies,
                Log.to("gateway", LogLevel.INFO, atInfo::add, Clock.systemUTC()),
                glm(500, GLM_ERROR), deepseek(200, SERVED));

        assertEquals(200, post(KEY, MESSAGES).statusCode());
        awaitRequestLine(atInfo);

        assertTrue(atInfo.stream().noneMatch(line -> line.contains("\"attempt_finished\"")),
                () -> "INFO must not carry per-attempt lines: " + atInfo);
    }

    @Test
    void aDatabaseOutageIsNotABadKey() throws Exception {
        // The policy store is down, so nobody can say whether the key is good:
        // the client gets the unknown-key 401 byte for byte, while the line says
        // the truth at ERROR — the cause, its stack, and no key id.
        KeyPolicySource outage = token -> {
            throw new PolicyLookupException(new SQLException("refused"));
        };
        boot(new Breakers(Clock.systemUTC()), outage, logs.log(), glm(200, SERVED));

        logs.clear();
        HttpResponse<byte[]> response = send(KEY, MESSAGES, HttpResponse.BodyHandlers.ofByteArray());
        JsonNode line = theRequestLine();

        assertEquals(401, response.statusCode());
        assertArrayEquals(AnthropicErrors.unauthorized(), response.body());
        assertEquals(1, logs.raw().size(), "one line, and it is the error: " + logs.raw());
        assertEquals("ERROR", line.path("level").asText(), line.toString());
        assertEquals(401, line.path("status").asInt());
        assertEquals("policy_lookup_failed", line.path("reason").asText());
        assertTrue(line.path("error").asText().contains("java.sql.SQLException: refused"), line.toString());
        assertTrue(line.has("stack"), line.toString());
        assertFalse(line.has("keyId"), line.toString());
        assertTrue(events.isEmpty(), "nothing was forwarded, so nothing is metered");
    }

    @Test
    void probesLeaveNoLine() throws Exception {
        // A liveness probe and a metrics scrape are not work: answered without a
        // line, or a scrape every few seconds would flood the log. A real request
        // follows as the barrier; every line in the capture must be that request's.
        boot(glm(200, SERVED));

        assertEquals(200, get("/healthz").statusCode());
        assertEquals(200, get("/metrics").statusCode());
        assertEquals(200, post(KEY, MESSAGES).statusCode());
        JsonNode line = theRequestLine();

        String requestId = line.path("requestId").asText();
        assertTrue(logs.all().stream().allMatch(l -> requestId.equals(l.path("requestId").asText())),
                () -> "a probe left a line: " + logs.raw());
    }
}
