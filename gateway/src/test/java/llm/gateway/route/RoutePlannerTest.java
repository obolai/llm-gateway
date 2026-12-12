package llm.gateway.route;

import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.Providers;
import llm.gateway.testsupport.MutableClock;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The planner turns (registry, configured providers, breaker states) into an
 * ordered hop list: home first with its failover pair behind it, an open or
 * backed-off home promoting the pair to the only hop, and no usable provider
 * at all being a refusal — never a hopeful forward.
 */
class RoutePlannerTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-10-29T10:00:00Z"));

    private static ProviderConfig config(String name) {
        return new ProviderConfig(name, URI.create("https://" + name + ".example/v1/messages"), "key");
    }

    private static ModelRegistry registryWithNoFailoverForGlm() {
        return new ModelRegistry("test",
                Map.of("glm-solo", new ModelEntry("glm-solo", "glm", "glm-solo", null)),
                Map.of("glm", List.of("streaming"), "deepseek", List.of("streaming")),
                Map.of());
    }

    @Test
    void healthyHomeYieldsHomeThenFailoverPair() {
        RoutePlanner planner = new RoutePlanner(testRegistry(),
                new Providers(Map.of("glm", config("glm"), "deepseek", config("deepseek"))),
                new Breakers(clock));

        List<RouteAttempt> attempts = planner.plan("glm-5.3");

        assertEquals(2, attempts.size());
        assertEquals("glm", attempts.get(0).provider());
        assertEquals("home", attempts.get(0).routeReason());
        assertEquals("glm-5.3", attempts.get(0).modelId());
        assertEquals("deepseek", attempts.get(1).provider());
        assertEquals("failover", attempts.get(1).routeReason());
        assertEquals("deepseek-v4-pro", attempts.get(1).modelId());
    }

    @Test
    void openHomeCircuitPromotesTheFailoverPairToTheOnlyAttempt() {
        Breakers breakers = new Breakers(clock);
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD; i++) {
            breakers.forProvider("glm").recordFailure();
        }
        RoutePlanner planner = new RoutePlanner(testRegistry(),
                new Providers(Map.of("glm", config("glm"), "deepseek", config("deepseek"))),
                breakers);

        List<RouteAttempt> attempts = planner.plan("glm-5.3");

        assertEquals(1, attempts.size(), "no waiting in front of a provider we believe is down");
        assertEquals("deepseek", attempts.get(0).provider());
        assertEquals("failover", attempts.get(0).routeReason());
    }

    @Test
    void backedOffHomePromotesTheFailoverPairToTheOnlyAttempt() {
        // A provider parked in the rate-limit backoff is as unreachable as an
        // open circuit, and the plan must say so with the same shape: dialing
        // into a known 429 spends the request's latency waiting to be told no.
        Breakers breakers = new Breakers(clock);
        breakers.forProvider("glm").recordFailure(CircuitBreaker.TOO_MANY_REQUESTS);
        RoutePlanner planner = new RoutePlanner(testRegistry(),
                new Providers(Map.of("glm", config("glm"), "deepseek", config("deepseek"))),
                breakers);

        List<RouteAttempt> attempts = planner.plan("glm-5.3");

        assertEquals(1, attempts.size());
        assertEquals("deepseek", attempts.get(0).provider());
        assertEquals("failover", attempts.get(0).routeReason());
    }

    @Test
    void backoffWithNoFailoverPairStillRoutesHome() {
        // The backoff is the same preference, never a pin: with nowhere to
        // fail over, a rate-limited home still serves — refusing would turn a
        // provider that answers 429 into a user-visible outage.
        Breakers breakers = new Breakers(clock);
        breakers.forProvider("glm").recordFailure(CircuitBreaker.TOO_MANY_REQUESTS);
        RoutePlanner planner = new RoutePlanner(registryWithNoFailoverForGlm(),
                new Providers(Map.of("glm", config("glm"))), breakers);

        List<RouteAttempt> attempts = planner.plan("glm-solo");

        assertEquals(1, attempts.size());
        assertEquals("glm", attempts.get(0).provider());
        assertEquals("home", attempts.get(0).routeReason());
    }

    @Test
    void freshBreakersPlansHomeFirstWhileAnotherInstanceIsParked() {
        // Breaker memory lives in process: a restart forgets a backoff
        // wholesale, so the first request after one plans the home first and
        // pays at most a probe — a still-parked neighbor instance with the
        // same frozen clock changes nothing about that.
        Breakers beforeRestart = new Breakers(clock);
        beforeRestart.forProvider("glm").recordFailure(CircuitBreaker.TOO_MANY_REQUESTS);
        assertFalse(beforeRestart.forProvider("glm").allows(), "the parked premise must hold");
        RoutePlanner restarted = new RoutePlanner(testRegistry(),
                new Providers(Map.of("glm", config("glm"), "deepseek", config("deepseek"))),
                new Breakers(clock));

        List<RouteAttempt> attempts = restarted.plan("glm-5.3");

        assertEquals(2, attempts.size());
        assertEquals("glm", attempts.get(0).provider());
        assertEquals("home", attempts.get(0).routeReason());
        assertEquals("deepseek", attempts.get(1).provider());
        assertEquals("failover", attempts.get(1).routeReason());
    }

    @Test
    void openCircuitWithNoFailoverPairStillRoutesHome() {
        // The breaker is a preference, never a pin: refusing to serve would
        // turn a degraded provider into a user-visible outage.
        Breakers breakers = new Breakers(clock);
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD; i++) {
            breakers.forProvider("glm").recordFailure();
        }
        RoutePlanner planner = new RoutePlanner(registryWithNoFailoverForGlm(),
                new Providers(Map.of("glm", config("glm"))), breakers);

        List<RouteAttempt> attempts = planner.plan("glm-solo");

        assertEquals(1, attempts.size());
        assertEquals("glm", attempts.get(0).provider());
        assertEquals("home", attempts.get(0).routeReason());
    }

    @Test
    void unconfiguredHomeProviderRefusesEvenWithConfiguredFailover() {
        // A missing home key is a config error the operator must see, not an
        // outage to route around — silently serving the pair would hide it.
        RoutePlanner planner = new RoutePlanner(testRegistry(),
                new Providers(Map.of("deepseek", config("deepseek"))), new Breakers(clock));

        RouteRefusedException e = assertThrows(RouteRefusedException.class,
                () -> planner.plan("glm-5.3"));
        assertTrue(e.getMessage().contains("provider not configured: glm"));
    }

    @Test
    void noConfiguredProviderAtAllIsARefusal() {
        RoutePlanner planner = new RoutePlanner(testRegistry(),
                new Providers(Map.of()), new Breakers(clock));

        RouteRefusedException e = assertThrows(RouteRefusedException.class,
                () -> planner.plan("glm-5.3"));
        assertTrue(e.getMessage().contains("provider not configured"));
    }

    @Test
    void unknownModelIsARefusal() {
        RoutePlanner planner = new RoutePlanner(testRegistry(),
                new Providers(Map.of("glm", config("glm"))), new Breakers(clock));

        RouteRefusedException e = assertThrows(RouteRefusedException.class,
                () -> planner.plan("no-such-model"));
        assertTrue(e.getMessage().contains("unknown model"));
    }

    private static ModelRegistry testRegistry() {
        return llm.gateway.testsupport.Fixtures.registry();
    }
}
