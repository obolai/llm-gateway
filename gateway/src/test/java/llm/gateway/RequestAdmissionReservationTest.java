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
import llm.gateway.testsupport.Fixtures;
import llm.gateway.testsupport.LogCapture;
import llm.gateway.testsupport.StatefulRedisClient;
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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What an admission leaves on the counters when it ends before the forward.
 * The correction that returns a reservation lives in the forward's finally,
 * so a request refused for want of a provider would book its estimate on
 * both counters forever — the route is planned first so that it never books
 * one, while a request that can be routed is still gated by enforcement.
 */
class RequestAdmissionReservationTest {

    private static final String KEY = "sk-llm-reserve";
    /** The spend a request reserves before the provider is called. */
    private static final long ESTIMATE_MICROS = 200_000;
    /** Fixed, so the counter keys the check and the correction write are exact. */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);
    private static final String DAY_KEY = "budget:9:20261209";
    private static final String MONTH_KEY = "budget:team:1:202612";
    private static final String USAGE = "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12}}";
    /** The 502 a route refusal has always answered with, byte for byte. */
    private static final byte[] ROUTE_REFUSED = ("{\"type\":\"error\",\"error\":{\"type\":\"api_error\","
            + "\"message\":\"no provider is available to serve this model\"}}")
            .getBytes(StandardCharsets.UTF_8);

    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    private final List<UsageEvent> events = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    private Metrics metrics;
    private HttpGatewayServer gateway;
    private FakeProvider provider;
    private StatefulRedisClient redis;

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) {
            gateway.close();
        }
        if (provider != null) {
            provider.close();
        }
    }

    /** Boots over glm only, on a key capped on both budgets, against a Redis that keeps its state. */
    private void boot() throws IOException {
        policies.put(KEY, new KeyPolicy(9, 1, "reserve", List.of("*"), 500, 0, 10_000, false));
        provider = FakeProvider.startJson(200, USAGE);
        metrics = new Metrics();
        redis = new StatefulRedisClient();
        Breakers breakers = new Breakers(Clock.systemUTC());
        gateway = new HttpGatewayServer(0, new MessagesHandler(policies, Fixtures.registry(),
                Fixtures.providers(new ProviderConfig("glm",
                        provider.baseUri().resolve("/v1/messages"), "k1")),
                new AnthropicProviderClient(), breakers, metrics,
                new Enforcement(redis, CLOCK, new EnforcementConfig(ESTIMATE_MICROS), metrics,
                        LogCapture.silent()),
                events::add, LogCapture.silent()),
                new ModelsHandler(policies, Fixtures.registry(), LogCapture.silent()),
                new AdminBreakersHandler(breakers, Fixtures.registry(), null, LogCapture.silent()),
                metrics);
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

    /** Waits for the request's usage event: the client's send can return before the handler's metering. */
    private void awaitEvent() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5_000);
        while (events.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, events.size(), "a served request is metered exactly once");
    }

    @Test
    void anUnroutableModelReservesNothingOnEitherCounter() throws Exception {
        // deepseek-v4-pro is in the registry but its provider key is not
        // configured: the request is refused before a provider is dialled,
        // and no correction exists on this leg — so nothing may be booked.
        boot();

        HttpResponse<byte[]> refused = post("deepseek-v4-pro");

        assertEquals(502, refused.statusCode());
        assertArrayEquals(ROUTE_REFUSED, refused.body(), "the refusal the client sees is unchanged");
        assertEquals(List.of(), redis.calls(), "a request that cannot be routed is never checked");
        assertEquals(List.of(), redis.writes(), "so it leaves nothing to correct");
        assertFalse(redis.exists(DAY_KEY), "the key's day counter must not come into existence");
        assertFalse(redis.exists(MONTH_KEY), "the team's month counter must not come into existence");
        assertTrue(provider.capturedRequests().isEmpty(), "no provider may be dialled");
    }

    @Test
    void aRoutableModelStillReservesBeforeItForwards() throws Exception {
        // The other half of the same rule: planning first must not cost the
        // forward its gate. A capped key that can be routed is checked, and
        // both counters are reserved for it.
        boot();

        HttpResponse<byte[]> served = post("glm-5.3");
        awaitEvent();

        assertEquals(200, served.statusCode());
        assertFalse(redis.calls().isEmpty(), "enforcement still gates the forward");
        assertTrue(redis.calls().getFirst().script().startsWith("-- BUDGET_CHECK.lua"),
                () -> "the first call is the reservation: " + redis.calls().getFirst().script());
        assertTrue(redis.exists(DAY_KEY), "the key's day was reserved");
        assertTrue(redis.exists(MONTH_KEY), "the team's month was reserved");
    }
}
