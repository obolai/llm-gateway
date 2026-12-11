package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import llm.contract.KeyPolicy;
import llm.contract.ModelRegistry;
import llm.contract.PriceEntry;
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
import llm.gateway.testsupport.StubExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The budget correction that trails a served response: the flat estimate a
 * budget-bearing key reserved at admission is replaced by what the response
 * actually cost, priced under the model that served it — the failover's
 * prices when the failover hop answered, zero when no usage arrived. The
 * correction rides behind the answer: a failing Redis or a model with no
 * price row lands in counters and logs, never in the response. Neither end
 * of the request may strand the other: the correction runs first and the
 * meter rides a finally.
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
    /** A usage block no provider should send: counts below zero would credit the key's budget. */
    private static final String NEGATIVE_USAGE = "{\"usage\":{\"input_tokens\":-1000000,"
            + "\"output_tokens\":-1000000,\"cache_creation_input_tokens\":-1000000,"
            + "\"cache_read_input_tokens\":-1000000}}";
    /** Long enough that a latency inflated by it cannot be mistaken for a fast provider call. */
    private static final long STALL_MS = 1_000;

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
        Breakers breakers = new Breakers(Clock.systemUTC());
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
                new AnthropicProviderClient(), breakers, metrics,
                new Enforcement(redisClient, CLOCK, new EnforcementConfig(ESTIMATE_MICROS),
                        metrics, logs.log()),
                events::add, logs.log()),
                new ModelsHandler(policies, registry, logs.log()),
                new AdminBreakersHandler(breakers, registry, null, LogCapture.silent()), metrics);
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

    /** As above, for the rates the codec's own validation would never let through. */
    private static ModelRegistry registryPricingGlm53(PriceEntry row) {
        ModelRegistry full = Fixtures.registry();
        Map<String, PriceEntry> prices = new LinkedHashMap<>(full.prices());
        prices.put("glm-5.3", row);
        return new ModelRegistry(full.version(), full.models(), full.capabilities(), Map.copyOf(prices));
    }

    /**
     * A registry whose price table cannot be read, so the correction throws
     * on a path that is not Redis: the case a plain swap of the two calls
     * would turn into a request that is never metered.
     */
    private static ModelRegistry unpriceableRegistry() {
        ModelRegistry full = Fixtures.registry();
        Map<String, PriceEntry> unreadable = new AbstractMap<String, PriceEntry>() {
            @Override
            public PriceEntry get(Object key) {
                throw new IllegalStateException("price table unreadable");
            }

            @Override
            public Set<Entry<String, PriceEntry>> entrySet() {
                return Set.of();
            }
        };
        return new ModelRegistry(full.version(), full.models(), full.capabilities(), unreadable);
    }

    /**
     * A handler over one provider, driven through a stub exchange so the
     * request — and whatever fails at its end — runs on the test's own thread.
     */
    private MessagesHandler stubHandler(KeyPolicy policy, FakeRedisClient redisClient, ModelRegistry registry,
                                        Consumer<UsageEvent> sink) {
        policies.put(KEY, policy);
        glm = FakeProvider.startJson(200, USAGE);
        redis = redisClient;
        metrics = new Metrics();
        return new MessagesHandler(policies, registry,
                Fixtures.providers(new ProviderConfig("glm", glm.baseUri().resolve("/v1/messages"), "k1")),
                new AnthropicProviderClient(), new Breakers(Clock.systemUTC()), metrics,
                new Enforcement(redisClient, CLOCK, new EnforcementConfig(ESTIMATE_MICROS), metrics, logs.log()),
                sink, logs.log());
    }

    @Test
    void servedUsageAdjustsBothCountersByActualMinusEstimate() throws Exception {
        // 33 in + 12 out + 10 cache-write + 100 cache-read tokens at the
        // served row (2/4/2/1 per million) cost 234 micros against the
        // 200,000 estimate: both counters move by the negative difference.
        boot(budgetKey(), new FakeRedisClient(List.of(1L), List.of(List.of(0L, 200_000L, 200_000L)), Set.of()),
                FakeProvider.startJson(200, USAGE), null);

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        awaitCalls(2);
        FakeRedisClient.Call adjust = redis.calls().get(1);
        assertEquals(List.of(DAY_KEY, MONTH_KEY), adjust.keys());
        assertEquals(List.of("-199766", DAY_TTL, MONTH_TTL), adjust.args());
    }

    @Test
    void failoverAdjustsUnderTheServingModelsPrices() throws Exception {
        // The home hop answers 500 and the failover hop serves the tokens,
        // so its row prices them (1/2/1/0.5 → 117 micros), not the
        // requested model's (2/4/2/1 → 234): the delta names the difference.
        boot(budgetKey(), new FakeRedisClient(List.of(1L), List.of(List.of(0L, 200_000L, 200_000L)), Set.of()),
                FakeProvider.startJson(500, "{\"error\":\"home busy\"}"),
                FakeProvider.startJson(200, USAGE));

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        assertEquals("deepseek-v4-pro", events.get(0).providerModel());
        awaitCalls(2);
        assertEquals(List.of("-199883", DAY_TTL, MONTH_TTL), redis.calls().get(1).args());
        assertEquals(117L, events.get(0).costMicros(),
                "the event carries the serving hop's price, not the requested model's");
    }

    @Test
    void samePriceFailoverPairStillRunsTheCorrection() throws Exception {
        // glm-4.6 and its failover deepseek-v4-pro share one price row, so
        // the delta cannot tell which row priced it — the lookup and the
        // correction still have to run, on that shared row's numbers.
        boot(budgetKey(), new FakeRedisClient(List.of(1L), List.of(List.of(0L, 200_000L, 200_000L)), Set.of()),
                FakeProvider.startJson(500, "{\"error\":\"home busy\"}"),
                FakeProvider.startJson(200, USAGE));

        HttpResponse<byte[]> served = post("glm-4.6");

        assertEquals(200, served.statusCode());
        awaitCalls(2);
        FakeRedisClient.Call adjust = redis.calls().get(1);
        assertEquals(List.of(DAY_KEY, MONTH_KEY), adjust.keys());
        assertEquals(List.of("-199883", DAY_TTL, MONTH_TTL), adjust.args());
    }

    @Test
    void usagelessCompletionStillReleasesTheWholeEstimate() throws Exception {
        // The only provider's port is dead and there is no failover: no
        // bytes arrive, the actual cost is zero, and the correction returns
        // the whole estimate — the 502 the client gets is unchanged.
        FakeProvider dead = FakeProvider.startJson(200, "{}");
        boot(dailyKey(), new FakeRedisClient(List.of(1L), List.of(List.of(0L, 200_000L, 0L)), Set.of()), dead, null);
        dead.close();

        HttpResponse<byte[]> failed = post("glm-5.3");

        assertEquals(502, failed.statusCode());
        awaitCalls(2);
        assertEquals(List.of(DAY_KEY), redis.calls().get(1).keys());
        assertEquals(List.of("-200000", DAY_TTL), redis.calls().get(1).args());
    }

    @Test
    void failingCorrectionLeavesTheServedResponseUntouched() throws Exception {
        // Redis dies between the admission check and the correction, so the
        // check passes and the correction fails: the answer stays exactly
        // what the provider sent, and the failure lands in log and counter.
        FakeRedisClient dying = new FakeRedisClient(List.of(), List.of(List.of(0L, 200_000L, 0L)),
                Set.of("budget:"));
        dying.unreachableFrom(2);
        boot(dailyKey(), dying, FakeProvider.startJson(200, USAGE), null);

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
        boot(dailyKey(), new FakeRedisClient(List.of(), List.of(List.of(0L, 200_000L, 0L)), Set.of()),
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

    @Test
    void theEventStampsTheCostTheCorrectionComputed() throws Exception {
        // The counters moved by actual − estimate with actual = 234 micros
        // (33 in + 12 out + 10 cache-write + 100 cache-read at glm-5.3's row,
        // 2/4/2/1 per million). The usage event must stamp that same 234 —
        // one computation shared by correction and meter, not two that could
        // disagree — next to the team the key belongs to and the price book
        // that priced it.
        boot(budgetKey(), new FakeRedisClient(List.of(1L), List.of(List.of(0L, 200_000L, 200_000L)), Set.of()),
                FakeProvider.startJson(200, USAGE), null);

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        UsageEvent event = events.get(0);
        assertEquals(234L, event.costMicros(), "the cost the correction computed, stamped as-is");
        assertEquals(1L, event.teamId(), "the key's team, for the ledger's attribution");
        assertEquals("test", event.priceBookVersion(), "the registry that priced the request");
    }

    @Test
    void anUnlimitedKeyStillStampsTheRowSPricedCost() throws Exception {
        // No budget was reserved, so no correction runs — but the event still
        // carries what the serving row prices. An unlimited key is not an
        // unpriced request: its rows must land in the ledger's sums, not in
        // its unpriced count.
        boot(unlimitedKey(), new FakeRedisClient(List.of(), Set.of()),
                FakeProvider.startJson(200, USAGE), null);

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        assertEquals(234L, events.get(0).costMicros());
    }

    @Test
    void negativeUsageCannotBecomeABudgetCredit() throws Exception {
        // A provider that reports negative token counts must not hand budget
        // back: the correction may release the reservation and no more, so
        // the delta is exactly what a usage-less answer would leave.
        boot(budgetKey(), new FakeRedisClient(List.of(1L), List.of(List.of(0L, 200_000L, 200_000L)), Set.of()),
                FakeProvider.startJson(200, NEGATIVE_USAGE), null);

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitCalls(2);
        assertEquals(List.of("-200000", DAY_TTL, MONTH_TTL), redis.calls().get(1).args());
    }

    @Test
    void aNegativePriceRowSkipsTheCorrectionAndNeverCredits() throws Exception {
        // The codec takes any JSON number as a rate, so a row can hold one
        // below zero: it would price the answer as a negative cost, handing
        // budget back beyond the reservation. Refused as a missing row is.
        boot(dailyKey(), new FakeRedisClient(List.of(), List.of(List.of(0L, 200_000L, 0L)), Set.of()),
                FakeProvider.startJson(200, USAGE), null,
                registryPricingGlm53(new PriceEntry("USD", new BigDecimal("-2.00"),
                        new BigDecimal("4.00"), new BigDecimal("2.00"), new BigDecimal("1.00"))));

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        logs.await("budget_adjust_failed");
        assertEquals(1, redis.calls().size(), "only the admission check ran; nothing was corrected");
        assertTrue(metrics.render().contains("gateway_budget_adjust_failures_total 1"),
                () -> "the skipped correction must be visible: " + metrics.render());
        assertEquals(33, events.get(0).inputTokens(), "metering still records what the provider reported");
        assertNull(events.get(0).costMicros(), "a negative rate is unpriced, not a credit");
    }

    @Test
    void aNonFinitePriceRowSkipsTheCorrectionRatherThanBillingZero() throws Exception {
        // A rate whose double is infinite cannot price anything: a zero count
        // makes the product NaN and Math.round(NaN) is 0 — a free answer —
        // while a real count overflows the sum into a credit. Refused, as a
        // missing row is.
        boot(dailyKey(), new FakeRedisClient(List.of(), List.of(List.of(0L, 200_000L, 0L)), Set.of()),
                FakeProvider.startJson(200, USAGE), null,
                registryPricingGlm53(new PriceEntry("USD", new BigDecimal("1e400"),
                        new BigDecimal("1e400"), new BigDecimal("1e400"), new BigDecimal("1e400"))));

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        logs.await("budget_adjust_failed");
        assertEquals(1, redis.calls().size(), "only the admission check ran; nothing was corrected");
        assertTrue(metrics.render().contains("gateway_budget_adjust_failures_total 1"),
                () -> "the skipped correction must be visible: " + metrics.render());
        assertEquals(12, events.get(0).outputTokens(), "metering still records what the provider reported");
        assertNull(events.get(0).costMicros(), "a non-finite rate is unpriced, not free");
    }

    @Test
    void aPriceRowThatOverflowsTheSumSkipsTheCorrectionAndNeverCredits() throws Exception {
        // A rate can be finite and still not be billable: every term saturates
        // and the four-term sum wraps to -4, so the delta would hand the key
        // 200,004 micros back. Refused exactly as a missing row is.
        boot(dailyKey(), new FakeRedisClient(List.of(1L), List.of(List.of(0L, 200_000L, 0L)), Set.of()),
                FakeProvider.startJson(200, USAGE), null,
                registryPricingGlm53(new PriceEntry("USD", new BigDecimal("1e19"),
                        new BigDecimal("1e19"), new BigDecimal("1e19"), new BigDecimal("1e19"))));

        HttpResponse<byte[]> served = post("glm-5.3");

        assertEquals(200, served.statusCode());
        awaitEvent();
        assertEquals(1, redis.calls().size(), "only the admission check ran; nothing was corrected");
        logs.await("budget_adjust_failed");
        assertTrue(metrics.render().contains("gateway_budget_adjust_failures_total 1"),
                () -> "the skipped correction must be visible: " + metrics.render());
        assertEquals(33, events.get(0).inputTokens(), "metering still records what the provider reported");
        assertNull(events.get(0).costMicros(), "an overflowing sum is unpriced, not free");
    }

    @Test
    void aThrowingUsageSinkStillLeavesTheReservationCorrected() {
        // The meter is the one thing that can fail once the answer is out.
        // The correction must not sit behind it: a sink that throws would
        // otherwise strand the reservation, and nothing later would return it.
        MessagesHandler handler = stubHandler(budgetKey(),
                new FakeRedisClient(List.of(1L), List.of(List.of(0L, 200_000L, 200_000L)), Set.of()),
                Fixtures.registry(), event -> {
                    throw new IllegalStateException("usage sink down");
                });

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> handler.handle(StubExchange.post(KEY, "{\"model\":\"glm-5.3\",\"messages\":[]}", null)));

        assertEquals(2, redis.calls().size(), "the reservation was corrected before the sink failed");
        assertEquals(List.of(DAY_KEY, MONTH_KEY), redis.calls().get(1).keys());
        assertEquals(List.of("-199766", DAY_TTL, MONTH_TTL), redis.calls().get(1).args());
        // The metering failure itself is not swallowed: it still escapes the
        // request path and lands in the request line.
        assertEquals("usage sink down", thrown.getMessage());
        JsonNode line = logs.await("request");
        assertEquals("internal_error", line.path("reason").asText(), line.toString());
    }

    @Test
    void aThrowingSerializerStillReachesTheRequestLine() {
        // An append that cannot reach Redis is the one metering failure the
        // request survives; an event that cannot even be serialized is not an
        // append failure. The exception escapes the request path and lands in
        // the request line, the reservation already corrected behind the
        // answer — the publisher's swallow is scoped to the append alone.
        FakeRedisClient scripted = new FakeRedisClient(List.of(1L),
                List.of(List.of(0L, 200_000L, 200_000L)), Set.of());
        Metrics publisherMetrics = new Metrics();
        MessagesHandler handler = stubHandler(budgetKey(), scripted, Fixtures.registry(),
                new llm.gateway.meter.UsagePublisher(scripted, Duration.ofMillis(100), event -> {
                    throw new IllegalStateException("serializer down");
                }, publisherMetrics, logs.log())::publish);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> handler.handle(StubExchange.post(KEY, "{\"model\":\"glm-5.3\",\"messages\":[]}", null)));

        assertEquals("serializer down", thrown.getMessage());
        assertEquals(2, redis.calls().size(), "the reservation was corrected before the sink failed");
        JsonNode line = logs.await("request");
        assertEquals("internal_error", line.path("reason").asText(), line.toString());
        assertTrue(publisherMetrics.render().lines()
                        .noneMatch(l -> l.startsWith("gateway_usage_events_dropped_total")),
                () -> "a serialization failure is not a dropped event: " + publisherMetrics.render());
    }

    @Test
    void aThrowingCorrectionStillMetersTheRequest() {
        // The other half of the same rule, and the reason the correction is
        // not simply swapped ahead of the meter: a correction that throws on
        // a path adjust does not guard must not cost the request its one
        // usage event.
        MessagesHandler handler = stubHandler(budgetKey(),
                new FakeRedisClient(List.of(1L), List.of(List.of(0L, 200_000L, 200_000L)), Set.of()),
                unpriceableRegistry(), events::add);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> handler.handle(StubExchange.post(KEY, "{\"model\":\"glm-5.3\",\"messages\":[]}", null)));

        assertEquals("price table unreadable", thrown.getMessage());
        assertEquals(1, events.size(), "the request is still metered exactly once");
        assertEquals(33, events.get(0).inputTokens(), "metering records what the provider reported");
        assertEquals(1, redis.calls().size(), "the correction never reached Redis");
        assertTrue(metrics.render().contains("gateway_usage_events_total 1"),
                () -> "the usage event must be counted: " + metrics.render());
    }

    @Test
    void aCorrectionThatBlocksDoesNotInflateTheMeteredLatency() throws IOException {
        // The usage event's latency describes the provider, so a correction
        // that stalls on Redis must not reach it: the request below is timed
        // end to end, and the metered latency stays far under the stall.
        FakeRedisClient stalling = new FakeRedisClient(List.of(1L),
                List.of(List.of(0L, 200_000L, 200_000L)), Set.of());
        stalling.stallFrom(2, STALL_MS);
        MessagesHandler handler = stubHandler(budgetKey(), stalling, Fixtures.registry(), events::add);

        long started = System.nanoTime();
        handler.handle(StubExchange.post(KEY, "{\"model\":\"glm-5.3\",\"messages\":[]}", null));
        long requestMs = (System.nanoTime() - started) / 1_000_000;

        assertTrue(requestMs >= STALL_MS, () -> "the correction must have blocked: " + requestMs + "ms");
        assertEquals(2, stalling.calls().size(), "the correction ran behind the answer");
        assertEquals(1, events.size(), "the request is metered exactly once");
        assertTrue(events.get(0).latencyMs() < STALL_MS / 2,
                () -> "latency must exclude the correction, was " + events.get(0).latencyMs() + "ms");
    }
}
