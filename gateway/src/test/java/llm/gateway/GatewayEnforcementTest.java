package llm.gateway;

import llm.contract.KeyPolicy;
import llm.contract.UsageEvent;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Admission-time enforcement as the client meets it over a real socket: a
 * request over its key's rate or budget caps is answered by the gateway
 * itself — 429, with Anthropic-shaped bodies pinned byte for byte — and a
 * budget counter that cannot be consulted fails closed with a 503. Nothing
 * over-limit ever reaches the provider; an unlimited key never asks Redis;
 * a lost rate limiter degrades open instead of blocking the request.
 */
class GatewayEnforcementTest {

    private static final String KEY = "sk-llm-enforce";
    private static final String MESSAGES = "{\"model\":\"glm-5.3\",\"messages\":[]}";
    /** The spend a request reserves before the provider is called. */
    private static final long ESTIMATE_MICROS = 200_000;

    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    private final List<UsageEvent> events = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    private Metrics metrics;
    private HttpGatewayServer gateway;
    private FakeProvider provider;
    private FakeRedisClient redis;

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) {
            gateway.close();
        }
        if (provider != null) {
            provider.close();
        }
    }

    /** Boots the gateway over a serving fake provider and the scripted Redis. */
    private void boot(KeyPolicy policy, FakeRedisClient redisClient) throws IOException {
        policies.put(KEY, policy);
        provider = FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12}}");
        metrics = new Metrics();
        redis = redisClient;
        Breakers breakers = new Breakers(Clock.systemUTC());
        gateway = new HttpGatewayServer(0, new MessagesHandler(policies, Fixtures.registry(),
                Fixtures.providers(new ProviderConfig("glm",
                        provider.baseUri().resolve("/v1/messages"), "provider-key")),
                new AnthropicProviderClient(), breakers, metrics,
                new Enforcement(redisClient, Clock.systemUTC(),
                        new EnforcementConfig(ESTIMATE_MICROS), metrics, LogCapture.silent()),
                events::add, LogCapture.silent()),
                new ModelsHandler(policies, Fixtures.registry(), LogCapture.silent()),
                new AdminBreakersHandler(breakers, Fixtures.registry(), null, LogCapture.silent()),
                metrics);
    }

    private HttpResponse<byte[]> post() throws Exception {
        return post(MESSAGES);
    }

    private HttpResponse<byte[]> post(String jsonBody) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + KEY)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(jsonBody.getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    /** A key capped only on requests per minute. */
    private static KeyPolicy rpmKey() {
        return new KeyPolicy(9, 1, "enforcement", List.of("*"), 0, 5, 0, false);
    }

    /**
     * Waits for the request's usage event: the client's send returns when the
     * last byte arrives, which can precede the handler thread's metering, so
     * the event is polled for rather than assumed.
     */
    private void awaitEvent() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5_000);
        while (events.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, events.size(), "a served request is metered exactly once");
    }

    /** A key capped only on its own daily spend, of the given cents. */
    private static KeyPolicy dailyKey(long cents) {
        return new KeyPolicy(9, 1, "enforcement", List.of("*"), cents, 0, 0, false);
    }

    @Test
    void rpmBreachAnswers429WithExactBodyAndRetryAfter() throws Exception {
        // Over the key's request rate: body and Retry-After header say the
        // same whole seconds, bytes pinned exactly. 1500 ms rounds up to 2 s —
        // a partial second still means "not before the next one".
        boot(rpmKey(), new FakeRedisClient(List.of(45_000L, 1_500L), Set.of()));

        HttpResponse<byte[]> denied = post();
        assertEquals(429, denied.statusCode());
        assertEquals("45", denied.headers().firstValue("Retry-After").orElse(""));
        assertArrayEquals(("{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\","
                + "\"message\":\"rpm limit reached for this key, retry after 45s\"}}")
                .getBytes(StandardCharsets.UTF_8), denied.body());

        HttpResponse<byte[]> partial = post();
        assertEquals(429, partial.statusCode());
        assertEquals("2", partial.headers().firstValue("Retry-After").orElse(""));
        assertArrayEquals(("{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\","
                + "\"message\":\"rpm limit reached for this key, retry after 2s\"}}")
                .getBytes(StandardCharsets.UTF_8), partial.body());

        assertTrue(provider.capturedRequests().isEmpty(), "an over-limit request never reaches the provider");
    }

    @Test
    void dailyCapBreachAnswers429NamingTheCapInDollars() throws Exception {
        // A cap that ran out names its dollar figure — comma-grouped, two
        // decimals — and says when the day resets. The cap here is 1,234,567
        // cents so the grouping is part of what is pinned.
        boot(dailyKey(1_234_567), new FakeRedisClient(List.of(), List.of(List.of(-1L, 0L, 0L)), Set.of()));

        HttpResponse<byte[]> denied = post();

        assertEquals(429, denied.statusCode());
        assertArrayEquals(("{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\","
                + "\"message\":\"daily cap $12,345.67 reached, resets 00:00 UTC\"}}")
                .getBytes(StandardCharsets.UTF_8), denied.body());
        assertTrue(denied.headers().firstValue("Retry-After").isEmpty(),
                "a budget refusal knows no retry time, so it sets none");
        assertTrue(provider.capturedRequests().isEmpty(), "an over-cap request never reaches the provider");
    }

    @Test
    void teamMonthlyCapBreachAnswers429NamingTheCapInDollars() throws Exception {
        // The team's monthly cap names its dollar figure too; it resets with
        // the month, so the message carries no reset time.
        boot(new KeyPolicy(9, 1, "enforcement", List.of("*"), 0, 0, 500, false),
                new FakeRedisClient(List.of(), List.of(List.of(-2L, 0L, 0L)), Set.of()));

        HttpResponse<byte[]> denied = post();

        assertEquals(429, denied.statusCode());
        assertArrayEquals(("{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\","
                + "\"message\":\"team monthly cap $5.00 reached\"}}")
                .getBytes(StandardCharsets.UTF_8), denied.body());
        assertTrue(provider.capturedRequests().isEmpty(), "an over-cap request never reaches the provider");
    }

    @Test
    void unreachableBudgetCounterFailsClosedWithExact503Body() throws Exception {
        // A budget counter that cannot be consulted is not admitted: spend
        // that cannot be checked must not flow. The body is overloaded-shaped
        // — the same "try again soon" clients already know — pinned exactly.
        boot(dailyKey(10_000), new FakeRedisClient(List.of(), Set.of("budget:")));

        HttpResponse<byte[]> unavailable = post();

        assertEquals(503, unavailable.statusCode());
        assertArrayEquals(("{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\","
                + "\"message\":\"rate limit and budget enforcement are unavailable, retry shortly\"}}")
                .getBytes(StandardCharsets.UTF_8), unavailable.body());
        assertTrue(provider.capturedRequests().isEmpty(), "nothing is forwarded while enforcement is down");
    }

    @Test
    void lostRateLimiterDegradesOpenForAKeyWithoutBudgets() throws Exception {
        // The 503 is for budget counters only. A key with no budgets whose
        // rate counter is unreachable is served — a lost limiter degrading to
        // unlimited is one degraded minute, not an outage — and counted.
        boot(rpmKey(), new FakeRedisClient(List.of(), Set.of("rl:")));

        HttpResponse<byte[]> served = post();
        awaitEvent();

        assertEquals(200, served.statusCode());
        assertTrue(metrics.render().contains("gateway_enforcement_degraded_total 1"),
                () -> "the degraded minute must be visible: " + metrics.render());
    }

    @Test
    void unlimitedKeyProceedsWithoutAskingRedis() throws Exception {
        // A key with no caps is never asked anything: Redis can be entirely
        // down and the request still goes through, with zero calls made.
        boot(new KeyPolicy(9, 1, "enforcement", List.of("*"), 0, 0, 0, false),
                new FakeRedisClient(List.of(), Set.of("")));

        HttpResponse<byte[]> served = post();
        awaitEvent();

        assertEquals(200, served.statusCode());
        assertTrue(redis.calls().isEmpty(), "an unlimited key makes no Redis call");
    }

    @Test
    void enforcementRunsAfterTheAllowlistPass() throws Exception {
        // A model the key may not serve is refused before enforcement is
        // asked: the allowlist verdict needs no counters, so Redis stays
        // untouched even though the key is rate-capped.
        boot(new KeyPolicy(9, 1, "enforcement", List.of("glm-4.6"), 0, 5, 0, false),
                new FakeRedisClient(List.of(), Set.of()));

        HttpResponse<byte[]> disallowed = post("{\"model\":\"deepseek-v4-pro\",\"messages\":[]}");

        assertEquals(403, disallowed.statusCode());
        assertTrue(redis.calls().isEmpty(), "an allowlist refusal never asks Redis");
        assertTrue(provider.capturedRequests().isEmpty(), "no provider may be dialled");
    }
}
