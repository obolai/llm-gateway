package llm.gateway;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import llm.contract.KeyPolicy;
import llm.contract.UsageEvent;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.ProviderResult;
import llm.gateway.testsupport.FakeKeyPolicySource;
import llm.gateway.testsupport.FakeProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Dispatch contract of spec step 9: every request that reaches the forward
 * attempt ends with exactly one UsageEvent and one metrics.request(status)
 * increment — including when the client connection dies before the response
 * can be written. Driven through a stub exchange so the write failure can be
 * forced at an exact point; no real socket is involved northbound.
 */
class MessagesHandlerMeteringTest {

    private static final String STATIC_KEY = "sk-llm-meter";

    private FakeProvider provider;

    @AfterEach
    void stop() {
        if (provider != null) {
            provider.close();
        }
    }

    @Test
    void responseHeaderWriteFailureStillMetersExactlyOnce() throws Exception {
        // The provider answers 200 with usage, but the client timed out during
        // the provider call and vanished: the exchange dies the moment the
        // gateway tries to start the response.
        provider = FakeProvider.startJson(200,
                "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12}}");
        Metrics metrics = new Metrics();
        List<UsageEvent> events = new ArrayList<>();
        CloseTrackingProviderClient client =
                new CloseTrackingProviderClient(new AnthropicProviderClient());
        MessagesHandler handler =
                handler(provider.baseUri().resolve("/v1/messages"), client, metrics, events);

        IOException broken = assertThrows(IOException.class, () -> handler.handle(
                StubExchange.post("{\"model\":\"glm-4.6\",\"messages\":[]}", "client vanished")));
        assertEquals("client vanished", broken.getMessage());
        assertEquals(1, client.streamCloses(),
                "provider body must be closed even when the client vanished before headers");

        assertEquals(1, events.size());
        UsageEvent event = events.get(0);
        assertEquals(200, event.status(), "intended status, though it never reached the client");
        assertEquals(0L, event.inputTokens(), "tee never started, so counts are zero");
        assertEquals(0L, event.outputTokens());
        assertSingleRequestIncrement(metrics, "200");
    }

    @Test
    void providerUnavailableWithUnwritableClientStillMetersExactlyOnce() throws Exception {
        // Dead provider port AND a client that cannot receive the 502: the
        // response is unwritable on both sides of the failure.
        FakeProvider dead = FakeProvider.startJson(200, "{}");
        URI endpoint = dead.baseUri().resolve("/v1/messages");
        dead.close();
        provider = dead;
        Metrics metrics = new Metrics();
        List<UsageEvent> events = new ArrayList<>();
        MessagesHandler handler = handler(endpoint, metrics, events);

        handler.handle(StubExchange.post("{\"model\":\"glm-4.6\",\"messages\":[]}", "client vanished"));

        assertEquals(1, events.size());
        UsageEvent event = events.get(0);
        assertEquals(502, event.status());
        assertEquals(0L, event.inputTokens());
        assertEquals(0L, event.outputTokens());
        assertSingleRequestIncrement(metrics, "502");
    }

    @Test
    void jsonUserIdMetersCleanSessionId() throws Exception {
        // Current Claude Code sends metadata.user_id as a JSON object; a naive
        // "session_" substring match shears off `id":"<uuid>"}` — punctuation
        // that then poisons session grouping in the usage ledger.
        provider = FakeProvider.startJson(200,
                "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12}}");
        List<UsageEvent> events = new ArrayList<>();
        MessagesHandler handler = handler(
                provider.baseUri().resolve("/v1/messages"), new Metrics(), events);

        assertThrows(IOException.class, () -> handler.handle(StubExchange.post(
                "{\"model\":\"glm-4.6\",\"messages\":[],\"metadata\":"
                        + "{\"user_id\":\"{\\\"session_id\\\":\\\"39f14736-588b-4119-8d7b-20fd467ab82b\\\"}\"}}",
                "client vanished")));

        assertEquals(1, events.size());
        assertEquals("39f14736-588b-4119-8d7b-20fd467ab82b", events.get(0).sessionId());
    }

    private static MessagesHandler handler(URI endpoint, Metrics metrics, List<UsageEvent> events) {
        return handler(endpoint, new AnthropicProviderClient(), metrics, events);
    }

    private static MessagesHandler handler(URI endpoint, ProviderClient client,
                                           Metrics metrics, List<UsageEvent> events) {
        FakeKeyPolicySource policies = new FakeKeyPolicySource();
        policies.put(STATIC_KEY, new KeyPolicy(1, 1, "metering", List.of("*"), 0, 0, false));
        return new MessagesHandler(
                policies,
                llm.gateway.testsupport.Fixtures.registry(),
                llm.gateway.testsupport.Fixtures.providers(
                        new ProviderConfig("glm", endpoint, "provider-key")),
                client,
                new llm.gateway.route.Breakers(java.time.Clock.systemUTC()),
                metrics,
                events::add);
    }

    /**
     * Decorates the southbound client so tests can observe whether the
     * provider body stream is closed on every exit path, not just the
     * happy one — an orphaned JDK response stream holds its connection
     * out of the pool until GC.
     */
    private static final class CloseTrackingProviderClient implements ProviderClient {

        private final ProviderClient delegate;
        private final AtomicInteger closes = new AtomicInteger();

        CloseTrackingProviderClient(ProviderClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ProviderResult send(URI endpoint, byte[] body, Map<String, String> forwardHeaders) {
            ProviderResult result = delegate.send(endpoint, body, forwardHeaders);
            InputStream tracked = new FilterInputStream(result.body()) {
                @Override
                public void close() throws IOException {
                    closes.incrementAndGet();
                    super.close();
                }
            };
            return new ProviderResult(result.status(), result.headers(), tracked);
        }

        int streamCloses() {
            return closes.get();
        }
    }

    private static void assertSingleRequestIncrement(Metrics metrics, String status) {
        assertEquals(List.of("gateway_requests_total{status=\"" + status + "\"} 1"),
                metrics.render().lines()
                        .filter(line -> line.startsWith("gateway_requests_total"))
                        .toList());
        assertTrue(metrics.render().contains("gateway_usage_events_total 1"));
    }

    /** Minimal northbound exchange; sendResponseHeaders always fails. */
    private static final class StubExchange extends HttpExchange {

        private final Headers requestHeaders = new Headers();
        private final Headers responseHeaders = new Headers();
        private final InputStream requestBody;
        private final IOException sendHeadersFailure;

        private StubExchange(InputStream requestBody, IOException sendHeadersFailure) {
            this.requestBody = requestBody;
            this.sendHeadersFailure = sendHeadersFailure;
        }

        static StubExchange post(String jsonBody, String sendHeadersFailure) {
            StubExchange exchange = new StubExchange(
                    new ByteArrayInputStream(jsonBody.getBytes(StandardCharsets.UTF_8)),
                    new IOException(sendHeadersFailure));
            exchange.requestHeaders.set("Authorization", "Bearer " + STATIC_KEY);
            exchange.requestHeaders.set("Content-Type", "application/json");
            return exchange;
        }

        @Override
        public Headers getRequestHeaders() {
            return requestHeaders;
        }

        @Override
        public Headers getResponseHeaders() {
            return responseHeaders;
        }

        @Override
        public InputStream getRequestBody() {
            return requestBody;
        }

        @Override
        public void sendResponseHeaders(int status, long responseLength) throws IOException {
            throw sendHeadersFailure;
        }

        @Override
        public OutputStream getResponseBody() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public void close() {
        }

        @Override
        public URI getRequestURI() {
            return URI.create("/v1/messages");
        }

        @Override
        public String getRequestMethod() {
            return "POST";
        }

        @Override
        public HttpContext getHttpContext() {
            return null;
        }

        @Override
        public InetSocketAddress getRemoteAddress() {
            return null;
        }

        @Override
        public int getResponseCode() {
            return 0;
        }

        @Override
        public InetSocketAddress getLocalAddress() {
            return null;
        }

        @Override
        public String getProtocol() {
            return "HTTP/1.1";
        }

        @Override
        public Object getAttribute(String name) {
            return null;
        }

        @Override
        public void setAttribute(String name, Object value) {
        }

        @Override
        public void setStreams(InputStream in, OutputStream out) {
        }

        @Override
        public HttpPrincipal getPrincipal() {
            return null;
        }
    }
}
