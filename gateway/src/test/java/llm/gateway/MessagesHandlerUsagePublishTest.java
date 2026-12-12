package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import llm.contract.KeyPolicy;
import llm.contract.ModelRegistry;
import llm.contract.UsageJson;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.EnforcementConfig;
import llm.gateway.meter.UsagePublisher;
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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The far end of metering: the event the handler computes leaves the process
 * through the stream publisher, on the wire carrying the cost the correction
 * computed, the key's team, and the price book that priced it. A Redis that
 * cannot take the event costs one counted warn — the served answer is
 * untouched, the request line stays clean — and an unpriced request publishes
 * a null cost, never an invented number.
 */
class MessagesHandlerUsagePublishTest {

    private static final String KEY = "sk-llm-publish";
    /** The spend a request reserves before the provider is called. */
    private static final long ESTIMATE_MICROS = 200_000;
    /** Fixed, so the day and month counter keys the correction writes are exact. */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-07-04T08:00:00Z"), ZoneOffset.UTC);
    private static final String USAGE = "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12,"
            + "\"cache_creation_input_tokens\":10,\"cache_read_input_tokens\":100}}";

    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    private final LogCapture logs = new LogCapture();
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    private Metrics metrics;
    private HttpGatewayServer gateway;
    private FakeProvider glm;
    private FakeRedisClient redis;

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) gateway.close();
        if (glm != null) glm.close();
    }

    /** Boots one provider behind the scripted Redis, with the real publisher as the usage sink. */
    private void boot(KeyPolicy policy, FakeRedisClient redisClient, ModelRegistry registry) throws IOException {
        policies.put(KEY, policy);
        glm = FakeProvider.startJson(200, USAGE);
        redis = redisClient;
        metrics = new Metrics();
        Breakers breakers = new Breakers(Clock.systemUTC());
        UsagePublisher publisher = new UsagePublisher(redis, Duration.ofMillis(100),
                UsageJson::serialize, metrics, logs.log());
        gateway = new HttpGatewayServer(0, new MessagesHandler(policies, registry,
                Fixtures.providers(new ProviderConfig("glm", glm.baseUri().resolve("/v1/messages"), "k1")),
                new AnthropicProviderClient(), breakers, metrics,
                new Enforcement(redis, CLOCK, new EnforcementConfig(ESTIMATE_MICROS), metrics, logs.log()),
                publisher::publish, logs.log()),
                new ModelsHandler(policies, registry, logs.log()),
                new AdminBreakersHandler(breakers, registry, null, LogCapture.silent()), metrics);
    }

    private HttpResponse<byte[]> post() throws Exception {
        return post("{\"model\":\"glm-5.3\",\"messages\":[]}");
    }

    private HttpResponse<byte[]> post(String bodyJson) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + KEY)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(bodyJson.getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    /** The publish call — the one call whose key is the stream — once the handler thread reaches it. */
    private FakeRedisClient.Call awaitPublish() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5_000);
        while (publishCall() == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        FakeRedisClient.Call publish = publishCall();
        assertTrue(publish != null, () -> "no publish reached Redis: " + redis.calls());
        return publish;
    }

    private FakeRedisClient.Call publishCall() {
        return redis.calls().stream()
                .filter(call -> call.keys().contains("usage:events"))
                .findFirst()
                .orElse(null);
    }

    /** A key with both budget tiers capped, so the correction and the publish share one scripted Redis. */
    private static KeyPolicy budgetKey() {
        return new KeyPolicy(9, 1, "publish", List.of("*"), 500, 0, 10_000, false);
    }

    /**
     * The one way to reach a missing price row: a registry wired past the
     * startup validation that rejects such wiring. The codec refuses a model
     * without a price row, so only a hand-built fixture can serve one.
     */
    private static ModelRegistry pricelessRegistry() {
        ModelRegistry full = Fixtures.registry();
        return new ModelRegistry(full.version(), full.models(), full.capabilities(), Map.of());
    }

    @Test
    void thePublishedJsonCarriesTheComputedCostTeamAndVersion() throws Exception {
        boot(budgetKey(), new FakeRedisClient(List.of(1L, 1L),
                List.of(List.of(0L, 200_000L, 200_000L)), Set.of()), Fixtures.registry());

        HttpResponse<byte[]> served = post();

        assertEquals(200, served.statusCode());
        JsonNode published = mapper.readTree(awaitPublish().args().getFirst());
        // 33 in + 12 out + 10 cache-write + 100 cache-read tokens at glm-5.3's
        // row (2/4/2/1 per million) cost 234 micros — the same figure the
        // budget correction moved the counters by.
        assertEquals(234L, published.path("costMicros").asLong(), published.toString());
        assertEquals(1L, published.path("teamId").asLong(), published.toString());
        assertEquals("test", published.path("priceBookVersion").asText(), published.toString());
        assertFalse(published.path("requestId").asText().isEmpty(),
                "the request log line and the ledger row join on this id");
    }

    @Test
    void anUnpricedRequestPublishesANullCost() throws Exception {
        boot(budgetKey(), new FakeRedisClient(List.of(1L),
                List.of(List.of(0L, 200_000L, 0L)), Set.of()), pricelessRegistry());

        HttpResponse<byte[]> served = post();

        assertEquals(200, served.statusCode());
        JsonNode published = mapper.readTree(awaitPublish().args().getFirst());
        assertTrue(published.has("costMicros"), "the field is present and null, not absent");
        assertTrue(published.path("costMicros").isNull(),
                "tokens stand on their own; no estimate or zero stands in for a price");
        assertEquals(33L, published.path("inputTokens").asLong(), published.toString());
    }

    @Test
    void aNulBearingSessionIdPublishesAsUnknownNotSheared() throws Exception {
        boot(budgetKey(), new FakeRedisClient(List.of(1L),
                List.of(List.of(0L, 200_000L, 200_000L)), Set.of()), Fixtures.registry());

        // The JSON escape \u0000 reaches the parser as a real NUL in the
        // extracted session id — a value the ledger column cannot store.
        HttpResponse<byte[]> served = post("{\"model\":\"glm-5.3\",\"messages\":[],"
                + "\"metadata\":{\"user_id\":\"a\\u0000b\"}}");

        assertEquals(200, served.statusCode(), "an unstorable session id is not the client's problem");
        JsonNode published = mapper.readTree(awaitPublish().args().getFirst());
        assertTrue(published.path("sessionId").isNull(),
                () -> "a session id the ledger cannot store is published as unknown: " + published);
    }

    @Test
    void aSurrogateBearingSessionIdPublishesAsUnknownNotMangled() throws Exception {
        boot(budgetKey(), new FakeRedisClient(List.of(1L),
                List.of(List.of(0L, 200_000L, 200_000L)), Set.of()), Fixtures.registry());

        // The JSON escape \ud800 reaches the parser as a lone high surrogate —
        // a char the wire encode's UTF-8 REPLACE would silently turn into '?'.
        HttpResponse<byte[]> served = post("{\"model\":\"glm-5.3\",\"messages\":[],"
                + "\"metadata\":{\"user_id\":\"a\\ud800b\"}}");

        assertEquals(200, served.statusCode(), "an unstorable session id is not the client's problem");
        String published = awaitPublish().args().getFirst();
        JsonNode event = mapper.readTree(published);
        assertTrue(event.path("sessionId").isNull(),
                () -> "a session id the wire would mangle is published as unknown: " + published);
        // The wire form is what Resp2Client sends: UTF-8 bytes, where an
        // unpaired surrogate REPLACEs to '?'. The mangled grouping key must
        // never reach the stream the ledger consumes.
        String wire = new String(published.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        assertFalse(wire.contains("a?b"), "the mangled '?' form never reaches the stream: " + wire);
    }

    @Test
    void aPublishFailureNeverReachesTheServedRequest() throws Exception {
        // The stream key is unreachable while the counters stay reachable:
        // admission and the correction succeed, the append is lost — counted,
        // warned once — and neither the answer nor the request line shows it.
        boot(budgetKey(), new FakeRedisClient(List.of(1L),
                List.of(List.of(0L, 200_000L, 200_000L)), Set.of("usage:events")), Fixtures.registry());

        HttpResponse<byte[]> served = post();

        assertEquals(200, served.statusCode());
        assertArrayEquals(USAGE.getBytes(StandardCharsets.UTF_8), served.body(),
                "the answer is exactly what the provider sent");
        awaitPublish();
        JsonNode warn = logs.await("usage_event_unpublished");
        assertEquals(3, redis.calls().size(),
                () -> "check, correction, publish attempt — the correction was not starved: " + redis.calls());
        assertTrue(metrics.render().contains("gateway_usage_events_dropped_total 1"),
                () -> "exactly one drop: " + metrics.render());
        JsonNode line = logs.await("request");
        assertFalse(line.has("reason"), () -> "the request line stays clean: " + line);
        assertEquals(line.path("requestId").asText(), warn.path("requestId").asText(),
                "the warn names the request whose event was lost");
    }
}
