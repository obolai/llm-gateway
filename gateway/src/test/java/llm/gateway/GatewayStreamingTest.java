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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The request-path contract of spec steps 8-9: chunks stream through as they
 * arrive, and every request that reaches the provider call ends with exactly
 * one UsageEvent plus one metrics increment — success, provider unavailable,
 * mid-stream abort, or a malformed provider body.
 */
class GatewayStreamingTest {

    private static final String STATIC_KEY = "sk-llm-stream";
    private static final long AWAIT_MS = 5_000;

    private FakeProvider provider;
    private HttpGatewayServer gateway;
    private Metrics metrics;
    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();
    // Written by gateway handler threads, polled by the test thread.
    private final List<UsageEvent> events = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) {
            gateway.close();
        }
        if (provider != null) {
            provider.close();
        }
    }

    private void boot(FakeProvider fake) throws IOException {
        boot(fake, fake.baseUri().resolve("/v1/messages"));
    }

    private void boot(FakeProvider fake, URI endpoint) throws IOException {
        provider = fake;
        metrics = new Metrics();
        policies.put(STATIC_KEY, new KeyPolicy(1, 1, "streaming", List.of("*"), 0, 0, 0, false));
        // The key is unlimited, so enforcement is never asked; an unexpected
        // call finds no scripted reply and fails the test rather than pass.
        Enforcement neverAsked = new Enforcement(new FakeRedisClient(List.of(), Set.of()),
                java.time.Clock.systemUTC(), new EnforcementConfig(200_000), metrics, LogCapture.silent());
        Breakers breakers = new Breakers(java.time.Clock.systemUTC());
        gateway = new HttpGatewayServer(0, new MessagesHandler(
                policies,
                Fixtures.registry(),
                Fixtures.providers(new ProviderConfig("glm", endpoint, "provider-key")),
                new AnthropicProviderClient(),
                breakers,
                metrics,
                neverAsked,
                events::add, LogCapture.silent()),
                new ModelsHandler(policies, Fixtures.registry(), LogCapture.silent()),
                new AdminBreakersHandler(breakers, Fixtures.registry(), null, LogCapture.silent()),
                metrics);
    }

    private HttpResponse<java.io.InputStream> postStream(String body) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body.getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
    }

    private void postAndDrain(String body) throws Exception {
        try (var in = postStream(body).body()) {
            in.readAllBytes();
        }
    }

    /** The usage event lands microseconds after the last response byte; poll briefly for it. */
    private List<UsageEvent> awaitEvents(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MS);
        while (events.size() < expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, events.size());
        synchronized (events) {
            return List.copyOf(events);
        }
    }

    @Test
    void streamsChunksAsTheyArriveAndMetersUsage() throws Exception {
        boot(FakeProvider.startSse(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1200,\"cache_creation_input_tokens\":5000,\"cache_read_input_tokens\":0}}}\n",
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}\n",
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":42}}\n",
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n"));

        HttpResponse<java.io.InputStream> response = postStream(
                "{\"model\":\"glm-4.6\",\"stream\":true,"
                        + "\"metadata\":{\"user_id\":\"user_a_session_s7\"},\"messages\":[]}");

        assertEquals(200, response.statusCode());
        assertEquals("text/event-stream", response.headers().firstValue("content-type").orElse(""));
        long eventCount = 1;
        long firstLineAt;
        long eofAt;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertTrue(reader.readLine().startsWith("event: message_start"));
            firstLineAt = System.nanoTime();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("event: ")) {
                    eventCount++;
                }
            }
        }
        eofAt = System.nanoTime();

        // All four events passed through, and the first one was readable while
        // the provider was still sleeping between its scripted writes — i.e.
        // chunks are forwarded as they arrive, not buffered until the end.
        assertEquals(4L, eventCount);
        assertTrue(firstLineAt < eofAt, "first chunk must arrive before the stream ends");

        UsageEvent event = awaitEvents(1).get(0);
        assertEquals(1200L, event.inputTokens());
        assertEquals(42L, event.outputTokens());
        assertEquals(5000L, event.cacheCreationTokens());
        assertEquals(0L, event.cacheReadTokens());
        assertEquals("s7", event.sessionId());
        assertEquals("glm", event.provider());
        assertEquals("glm-4.6", event.providerModel());
        assertEquals("home", event.routeReason());
        assertEquals(200, event.status());
        assertTrue(event.ttftMs() >= 0);
        assertTrue(event.latencyMs() >= event.ttftMs());

        String rendered = metrics.render();
        assertTrue(rendered.contains("gateway_requests_total{status=\"200\"} 1"));
        assertTrue(rendered.contains("gateway_usage_events_total 1"));
        assertTrue(rendered.contains("gateway_streams_active 0"));
    }

    @Test
    void nonStreamingResponseMetersUsageFromJsonBody() throws Exception {
        boot(FakeProvider.startJson(200,
                "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12,\"cache_read_input_tokens\":4400}}"));

        postAndDrain("{\"model\":\"glm-4.6\",\"messages\":[]}");

        UsageEvent event = awaitEvents(1).get(0);
        assertEquals(33L, event.inputTokens());
        assertEquals(12L, event.outputTokens());
        assertEquals(4400L, event.cacheReadTokens());
        assertEquals(0L, event.cacheCreationTokens());
        assertEquals(200, event.status());
        assertTrue(metrics.render().contains("gateway_streams_active 0"));
    }

    @Test
    void providerUnavailableMetersOneZeroTokenEvent() throws Exception {
        // A provider that existed just long enough to hand us a port, then died:
        // connect is refused, so no bytes ever arrive from the provider.
        FakeProvider dead = FakeProvider.startJson(200, "{}");
        URI endpoint = dead.baseUri().resolve("/v1/messages");
        dead.close();
        boot(dead, endpoint);

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(
                                "{\"model\":\"glm-4.6\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(502, response.statusCode());
        UsageEvent event = awaitEvents(1).get(0);
        assertEquals(502, event.status());
        assertEquals(0L, event.inputTokens());
        assertEquals(0L, event.outputTokens());
        assertEquals(0L, event.cacheCreationTokens());
        assertEquals(0L, event.cacheReadTokens());
        String rendered = metrics.render();
        assertTrue(rendered.contains("gateway_requests_total{status=\"502\"} 1"));
        assertTrue(rendered.contains("gateway_usage_events_total 1"));
    }

    @Test
    void clientAbortMidStreamStillMetersExactlyOnce() throws Exception {
        boot(FakeProvider.startSse(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1200,\"cache_creation_input_tokens\":5000,\"cache_read_input_tokens\":0}}}\n",
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}\n",
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":42}}\n",
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n"));

        HttpResponse<java.io.InputStream> response = postStream(
                "{\"model\":\"glm-4.6\",\"stream\":true,\"messages\":[]}");

        // Read the first chunk, then hang up mid-stream (the provider is still
        // sleeping between its scripted writes).
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertTrue(reader.readLine().startsWith("event: message_start"));
        }

        UsageEvent event = awaitEvents(1).get(0);
        assertEquals(200, event.status());
        // message_start was delivered and teed before the hang-up; later events
        // may or may not have made it past the broken pipe, so only the first
        // event's counts are deterministic.
        assertEquals(1200L, event.inputTokens());
        assertEquals(5000L, event.cacheCreationTokens());
        String rendered = metrics.render();
        assertTrue(rendered.contains("gateway_usage_events_total 1"));
        assertTrue(rendered.contains("gateway_streams_active 0"),
                "streams_active gauge must return to 0 after a mid-stream abort");
    }

    @Test
    void malformedProviderBodyStillMetersOnceAndPassesThrough() throws Exception {
        boot(FakeProvider.startJson(502, "upstream exploded (not json)"));

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(
                                "{\"model\":\"glm-4.6\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        // Bytes still pass through verbatim; metering degrades to zeros.
        assertEquals(502, response.statusCode());
        assertEquals("upstream exploded (not json)",
                new String(response.body(), StandardCharsets.UTF_8));
        UsageEvent event = awaitEvents(1).get(0);
        assertEquals(502, event.status());
        assertEquals(0L, event.inputTokens());
        assertEquals(0L, event.outputTokens());
        assertTrue(metrics.render().contains("gateway_usage_events_total 1"));
    }
}
