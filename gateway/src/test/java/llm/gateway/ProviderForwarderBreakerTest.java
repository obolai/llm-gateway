package llm.gateway;

import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.ProviderResult;
import llm.gateway.route.Breakers;
import llm.gateway.route.CircuitBreaker;
import llm.gateway.route.RouteAttempt;
import llm.gateway.testsupport.LogCapture;
import llm.gateway.testsupport.MutableClock;
import llm.gateway.testsupport.StubExchange;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the forwarder tells the breaker, and what the telling makes visible:
 * a status the provider answered routes 429s into the backoff and everything
 * else into the ordinary count, and every observable state change increments
 * exactly its labeled transition counter and says exactly one line — the
 * probe's own result line included.
 */
class ProviderForwarderBreakerTest {

    private static final String BODY = "{\"model\":\"glm-5.3\",\"messages\":[]}";

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-11T10:00:00Z"));
    private final Breakers breakers = new Breakers(clock);
    private final Metrics metrics = new Metrics();
    private final LogCapture logs = new LogCapture();

    /** Serves the given statuses in order, one per send, counting body closes. */
    private static final class ScriptedClient implements ProviderClient {

        private final ArrayDeque<Integer> statuses;
        private final AtomicInteger closes = new AtomicInteger();

        ScriptedClient(Integer... statuses) {
            this.statuses = new ArrayDeque<>(List.of(statuses));
        }

        @Override
        public ProviderResult send(URI endpoint, byte[] body, Map<String, String> forwardHeaders) {
            InputStream bodyStream = new FilterInputStream(
                    new ByteArrayInputStream(BODY.getBytes(StandardCharsets.UTF_8))) {
                @Override
                public void close() throws IOException {
                    closes.incrementAndGet();
                    super.close();
                }
            };
            return new ProviderResult(statuses.removeFirst(), Map.of(), bodyStream);
        }
    }

    private static final ProviderConfig GLM =
            new ProviderConfig("glm", URI.create("http://glm.test/v1/messages"), "k1");
    private static final ProviderConfig DEEPSEEK =
            new ProviderConfig("deepseek", URI.create("http://deepseek.test/v1/messages"), "k2");

    private static RouteAttempt home() {
        return new RouteAttempt("glm", GLM, "glm-5.3", "home");
    }

    private static RouteAttempt failover() {
        return new RouteAttempt("deepseek", DEEPSEEK, "deepseek-v4-pro", "failover");
    }

    private ProviderForwarder.Served forward(ProviderForwarder forwarder, List<RouteAttempt> attempts)
            throws IOException {
        return forwarder.forward(StubExchange.post("sk-any", BODY, null),
                BODY.getBytes(StandardCharsets.UTF_8),
                new llm.gateway.body.RequestFacts("glm-5.3", "u", false), attempts, logs.log());
    }

    /** One request over the failover pair; the fake statuses answer in order. */
    private ProviderForwarder.Served request(ProviderForwarder forwarder, int homeStatus, int failoverStatus)
            throws IOException {
        return forward(forwarder, List.of(home(), failover()));
    }

    /** The transition counter lines, exactly as rendered. */
    private List<String> transitionLines() {
        return metrics.render().lines()
                .filter(line -> line.startsWith("gateway_breaker_transitions_total"))
                .toList();
    }

    @Test
    void a429OnTheDiscardPathParksTheBreakerAndClosesTheBody() throws Exception {
        ScriptedClient client = new ScriptedClient(429, 200);
        ProviderForwarder forwarder = new ProviderForwarder(client, breakers, metrics);

        ProviderForwarder.Served served = request(forwarder, 429, 200);

        assertEquals(200, served.result().status(), "the failover hop served the request");
        CircuitBreaker.Snapshot glm = breakers.forProvider("glm").snapshot();
        assertEquals("backoff", glm.state(), "the first 429 parks, it does not count toward five");
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_1), glm.backoffUntil());
        assertEquals(1, client.closes.get(), "the discarded 429 body must be closed, never read");
        assertEquals(List.of("gateway_breaker_transitions_total{provider=\"glm\",state=\"backoff\"} 1"),
                transitionLines());
        JsonNode parked = logs.await("backoff");
        assertEquals("WARN", parked.path("level").asText());
        assertEquals("glm", parked.path("provider").asText());
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_1).toString(),
                parked.path("until").asText());
    }

    @Test
    void a500KeepsOrdinaryAccounting() throws Exception {
        ScriptedClient client = new ScriptedClient(500, 200, 500, 200, 500, 200, 500, 200, 500, 200);
        ProviderForwarder forwarder = new ProviderForwarder(client, breakers, metrics);

        ProviderForwarder.Served served = request(forwarder, 500, 200);

        assertEquals(200, served.result().status());
        CircuitBreaker.Snapshot glm = breakers.forProvider("glm").snapshot();
        assertEquals("closed", glm.state(), "one 500 is one failure toward five, not a park");
        assertEquals(0, glm.streak());
        assertNull(glm.backoffUntil());
        assertTrue(transitionLines().isEmpty(), "no observable change, no counter");
        assertTrue(logs.raw().stream().noneMatch(line -> line.contains("\"event\":\"backoff\"")),
                logs.raw().toString());

        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD - 1; i++) {
            request(forwarder, 500, 200);
        }
        assertEquals("open", breakers.forProvider("glm").state(),
                "five consecutive non-429 failures still open the circuit");
    }

    @Test
    void aFullCycleCountsExactlyItsLabeledTransitions() throws Exception {
        ScriptedClient client = new ScriptedClient(
                500, 200, 500, 200, 500, 200, 500, 200, 500, 200,   // five failed requests
                429,                                                  // the terminal 429: open parks
                200, 200, 200);                                       // three probe successes
        ProviderForwarder forwarder = new ProviderForwarder(client, breakers, metrics);

        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD; i++) {
            assertEquals(200, request(forwarder, 500, 200).result().status());
        }
        assertEquals("open", breakers.forProvider("glm").state());

        // The last attempt answers 429 with no pair to move to: it passes
        // through verbatim and parks the provider.
        ProviderForwarder.Served terminal = forward(forwarder, List.of(home()));
        assertEquals(429, terminal.result().status());
        assertEquals("backoff", breakers.forProvider("glm").state());

        // The backoff elapses; the planner admits one probe per window, and
        // each probe's report is the forwarder's to observe.
        for (int probe = 1; probe <= CircuitBreaker.RECOVERY_PROBES; probe++) {
            clock.advance(Duration.ofSeconds(31));
            assertTrue(breakers.forProvider("glm").allows(), "probe " + probe + " is admitted");
            assertEquals(200, forward(forwarder, List.of(home())).result().status());
            assertEquals(probe == CircuitBreaker.RECOVERY_PROBES ? "closed" : "open",
                    breakers.forProvider("glm").state());
        }

        // Threshold open, two partial-success returns to open, one close;
        // three probe reports; the one park. Exactly these, no more.
        assertEquals(List.of(
                "gateway_breaker_transitions_total{provider=\"glm\",state=\"backoff\"} 1",
                "gateway_breaker_transitions_total{provider=\"glm\",state=\"closed\"} 1",
                "gateway_breaker_transitions_total{provider=\"glm\",state=\"half-open\"} 3",
                "gateway_breaker_transitions_total{provider=\"glm\",state=\"open\"} 3"),
                transitionLines());
        assertTrue(metrics.render().contains("# TYPE gateway_breaker_transitions_total counter"));

        List<JsonNode> probes = logs.awaitCount("probe_result", CircuitBreaker.RECOVERY_PROBES);
        for (int i = 0; i < probes.size(); i++) {
            assertEquals("INFO", probes.get(i).path("level").asText());
            assertEquals("glm", probes.get(i).path("provider").asText());
            assertEquals("success", probes.get(i).path("outcome").asText());
            assertEquals(i + 1, probes.get(i).path("streak").asInt());
            assertEquals(CircuitBreaker.RECOVERY_PROBES, probes.get(i).path("needed").asInt());
        }
        assertEquals(1, logs.all().stream().filter(line -> "backoff".equals(line.path("event").asText())).count());
        assertEquals(1, logs.all().stream().filter(line -> "circuit_close".equals(line.path("event").asText())).count());
        assertEquals(3, logs.all().stream().filter(line -> "circuit_open".equals(line.path("event").asText())).count());
    }

    @Test
    void aFailedProbeReportsItsFailureAndReopens() throws Exception {
        ScriptedClient client = new ScriptedClient(500, 200, 500, 200, 500, 200, 500, 200, 500, 200, 500);
        ProviderForwarder forwarder = new ProviderForwarder(client, breakers, metrics);

        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD; i++) {
            request(forwarder, 500, 200);
        }
        clock.advance(Duration.ofSeconds(31));
        assertTrue(breakers.forProvider("glm").allows());

        assertEquals(500, forward(forwarder, List.of(home())).result().status());

        JsonNode failed = logs.await("probe_result");
        assertEquals("failure", failed.path("outcome").asText());
        assertEquals(0, failed.path("streak").asInt(), "a failed probe resets the streak");
        assertEquals(CircuitBreaker.RECOVERY_PROBES, failed.path("needed").asInt());
        // Two opens are correct: the threshold open, then the failed probe's re-open.
        List<JsonNode> opens = logs.awaitCount("circuit_open", 2);
        JsonNode reopened = opens.getLast();
        assertEquals("WARN", reopened.path("level").asText());
        assertEquals("glm", reopened.path("provider").asText());
        assertEquals(List.of(
                "gateway_breaker_transitions_total{provider=\"glm\",state=\"half-open\"} 1",
                "gateway_breaker_transitions_total{provider=\"glm\",state=\"open\"} 2"),
                transitionLines());
    }

    @Test
    void a429AtTheExpiryProbeEscalatesTheBackoff() throws Exception {
        ScriptedClient client = new ScriptedClient(429, 429);
        ProviderForwarder forwarder = new ProviderForwarder(client, breakers, metrics);

        forward(forwarder, List.of(home()));
        assertEquals("backoff", breakers.forProvider("glm").state());

        clock.advance(Duration.ofSeconds(31));
        assertTrue(breakers.forProvider("glm").allows());
        forward(forwarder, List.of(home()));

        assertEquals("backoff", breakers.forProvider("glm").state());
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_2),
                breakers.forProvider("glm").snapshot().backoffUntil(),
                "the probe's 429 escalates to the second slot");
        assertEquals(List.of(
                "gateway_breaker_transitions_total{provider=\"glm\",state=\"backoff\"} 2",
                "gateway_breaker_transitions_total{provider=\"glm\",state=\"half-open\"} 1"),
                transitionLines());
    }
}
