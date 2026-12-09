package llm.gateway;

import llm.contract.KeyPolicy;
import llm.contract.ModelRegistry;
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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The budget correction that trails a served response: the flat estimate a
 * budget-bearing key reserved at admission is replaced by what the response
 * actually cost, priced under the model that served it — the failover's
 * prices when the failover hop answered, zero when no usage arrived. The
 * correction rides behind the answer: a failing Redis or a model with no
 * price row lands in counters and logs, never in the response.
 */
class MessagesHandlerBudgetAdjustTest {

    private static final String KEY = "sk-llm-adjust";
    /** The spend a request reserves before the provider is called. */
    private static final long ESTIMATE_MICROS = 200_000;
    /** Fixed, so the day and month counter keys the correction writes are exact. */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-07-04T08:00:00Z"), ZoneOffset.UTC);
    private static final String DAY_KEY = "budget:9:20260704";
    private static final String MONTH_KEY = "budget:team:1:202607";
    private static final String DAY_TTL = "144000000";
    private static final String MONTH_TTL = "3456000000";
    private static final String USAGE = "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12,"
            + "\"cache_creation_input_tokens\":10,\"cache_read_input_tokens\":100}}";

    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    private final List<UsageEvent> events = new CopyOnWriteArrayList<>();
    private final LogCapture logs = new LogCapture();
    private final HttpClient http = HttpClient.newHttpClient();

    private Metrics metrics;
    private HttpGatewayServer gateway;
    private FakeProvider glm;
    private FakeProvider deepseek;
    private FakeRedisClient redis;

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) gateway.close();
        if (glm != null) glm.close();
        if (deepseek != null) deepseek.close();
    }

    /** Boots over the given providers (null = not configured) and the scripted Redis. */
    private void boot(KeyPolicy policy, FakeRedisClient redisClient,
                      FakeProvider glmFake, FakeProvider deepseekFake) throws IOException {
        boot(policy, redisClient, glmFake, deepseekFake, Fixtures.registry());
    }

    /** As above, with the registry of the test's choosing. */
    private void boot(KeyPolicy policy, FakeRedisClient redisClient, FakeProvider glmFake,
                      FakeProvider deepseekFake, ModelRegistry registry) throws IOException {
        policies.put(KEY, policy);
        glm = glmFake;
        deepseek = deepseekFake;
        redis = redisClient;
        metrics = new Metrics();
        List<ProviderConfig> configs = new ArrayList<>();
        if (glmFake != null) {
            configs.add(new ProviderConfig("glm", glmFake.baseUri().resolve("/v1/messages"), "k1"));
        }
        if (deepseekFake != null) {
            configs.add(new ProviderConfig("deepseek",
                    deepseekFake.baseUri().resolve("/v1/messages"), "k2"));
        }
        gateway = new HttpGatewayServer(0, new MessagesHandler(policies, registry,
                Fixtures.providers(configs.toArray(new ProviderConfig[0])),
                new AnthropicProviderClient(), new Breakers(Clock.systemUTC()), metrics,
                new Enforcement(redisClient, CLOCK, new EnforcementConfig(ESTIMATE_MICROS),
                        metrics, logs.log()),
                events::add, logs.log()), metrics);
    }

    private HttpResponse<byte[]> post(String model) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + KEY)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(
                                ("{\"model\":\"" + model + "\",\"messages\":[]}")
                                        .getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    /** A key with both budget tiers capped, so both counters are reserved and corrected. */
    private static KeyPolicy budgetKey() {
        return new KeyPolicy(9, 1, "adjust", List.of("*"), 500, 0, 10_000, false);
    }

    /** A key capped only on its daily spend: the check reads one counter, the correction writes both. */
    private static KeyPolicy dailyKey() {
        return new KeyPolicy(9, 1, "adjust", List.of("*"), 500, 0, 0, false);
    }

    private static KeyPolicy unlimitedKey() {
        return new KeyPolicy(9, 1, "adjust", List.of("*"), 0, 0, 0, false);
    }

    /** Waits for the request's usage event — the client's send can return before the handler's metering. */
    private void awaitEvent() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5_000);
        while (events.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, events.size(), "a served request is metered exactly once");
    }

    /** Waits until the gateway has issued n Redis calls — the correction trails the response. */
    private void awaitCalls(int n) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5_000);
        while (redis.calls().size() < n && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(n, redis.calls().size(),
                () -> "expected " + n + " Redis calls, got " + redis.calls());
    }

    /**
     * The one way to reach the missing-price guard: a registry wired past the
     * startup validation that rejects such wiring. The codec refuses a model
     * without a price row, so only a hand-built fixture can serve one.
     */
    private static ModelRegistry pricelessRegistry() {
        ModelRegistry full = Fixtures.registry();
        return new ModelRegistry(full.version(), full.models(), full.capabilities(), Map.of());
    }

    @Test
    void servedUsageAdjustsBothCountersByActualMinusEstimate() throws Exception {
        // 33 in + 12 out + 10 cache-write + 100 cache-read tokens at the
        // served row (2/4/2/1 per million) cost 234 micros against the
        // 200,000 estimate: both counters move by the negative difference.
        boot(budgetKey(), new FakeRedisClient(List.of(0L, 0L, 1L), Set.of()),
                FakeProvider.startJson(200, USAGE), null);

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        awaitCalls(3);
        FakeRedisClient.Call adjust = redis.calls().get(2);
        assertEquals(List.of(DAY_KEY, MONTH_KEY), adjust.keys());
        assertEquals(List.of("-199766", DAY_TTL, MONTH_TTL), adjust.args());
    }

    @Test
    void failoverAdjustsUnderTheServingModelsPrices() throws Exception {
        // The home hop answers 500 and the failover hop serves the tokens,
        // so its row prices them (1/2/1/0.5 → 117 micros), not the
        // requested model's (2/4/2/1 → 234): the delta names the difference.
        boot(budgetKey(), new FakeRedisClient(List.of(0L, 0L, 1L), Set.of()),
                FakeProvider.startJson(500, "{\"error\":\"home busy\"}"),
                FakeProvider.startJson(200, USAGE));

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        assertEquals("deepseek-v4-pro", events.get(0).providerModel());
        awaitCalls(3);
        assertEquals(List.of("-199883", DAY_TTL, MONTH_TTL), redis.calls().get(2).args());
    }

    @Test
    void samePriceFailoverPairStillRunsTheCorrection() throws Exception {
        // glm-4.6 and its failover deepseek-v4-pro share one price row, so
        // the delta cannot tell which row priced it — the lookup and the
        // correction still have to run, on that shared row's numbers.
        boot(budgetKey(), new FakeRedisClient(List.of(0L, 0L, 1L), Set.of()),
                FakeProvider.startJson(500, "{\"error\":\"home busy\"}"),
                FakeProvider.startJson(200, USAGE));

        HttpResponse<byte[]> served = post("glm-4.6");

        assertEquals(200, served.statusCode());
        awaitCalls(3);
        FakeRedisClient.Call adjust = redis.calls().get(2);
        assertEquals(List.of(DAY_KEY, MONTH_KEY), adjust.keys());
        assertEquals(List.of("-199883", DAY_TTL, MONTH_TTL), adjust.args());
    }

    @Test
    void usagelessCompletionStillReleasesTheWholeEstimate() throws Exception {
        // The only provider's port is dead and there is no failover: no
        // bytes arrive, the actual cost is zero, and the correction returns
        // the whole estimate — the 502 the client gets is unchanged.
        FakeProvider dead = FakeProvider.startJson(200, "{}");
        boot(dailyKey(), new FakeRedisClient(List.of(0L, 1L), Set.of()), dead, null);
        dead.close();

        HttpResponse<byte[]> failed = post("glm-5.3");

        assertEquals(502, failed.statusCode());
        awaitCalls(2);
        assertEquals(List.of("-200000", DAY_TTL, MONTH_TTL), redis.calls().get(1).args());
    }

    @Test
    void failingCorrectionLeavesTheServedResponseUntouched() throws Exception {
        // The team counter's key is the unreachable one, so the check (day
        // key only) passes and the correction dies: the answer stays exactly
        // what the provider sent, and the failure lands in log and counter.
        boot(dailyKey(), new FakeRedisClient(List.of(0L), Set.of("budget:team:")),
                FakeProvider.startJson(200, USAGE), null);

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        assertArrayEquals(USAGE.getBytes(StandardCharsets.UTF_8), served.body());
        awaitCalls(2);
        logs.await("budget_adjust_failed");
        assertTrue(metrics.render().contains("gateway_budget_adjust_failures_total 1"),
                () -> "the failed correction must be visible: " + metrics.render());
    }

    @Test
    void servedModelWithoutAPriceRowSkipsTheCorrection() throws Exception {
        // A registry wired past its startup validation serves a model with
        // no price row: the correction is skipped and said so, and the
        // reservation stays standing rather than pricing a guess.
        boot(dailyKey(), new FakeRedisClient(List.of(0L), Set.of()),
                FakeProvider.startJson(200, USAGE), null, pricelessRegistry());

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        logs.await("budget_adjust_failed");
        assertEquals(1, redis.calls().size(), "only the admission check ran; nothing was corrected");
        assertTrue(metrics.render().contains("gateway_budget_adjust_failures_total 1"),
                () -> "the skipped correction must be visible: " + metrics.render());
    }

    @Test
    void unlimitedKeyNeverIssuesTheCorrection() throws Exception {
        // No budget was reserved, so none is corrected: the usage is metered
        // and priced nowhere. Any Redis call would find no scripted reply
        // and fail the test outright.
        boot(unlimitedKey(), new FakeRedisClient(List.of(), Set.of()),
                FakeProvider.startJson(200, USAGE), null);

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        assertTrue(redis.calls().isEmpty(), "an unlimited key reserves nothing to correct");
    }
}
