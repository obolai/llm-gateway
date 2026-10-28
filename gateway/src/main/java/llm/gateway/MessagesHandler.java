package llm.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import llm.contract.KeyPolicy;
import llm.contract.UsageEvent;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.body.RequestBodyTee;
import llm.gateway.body.RequestFacts;
import llm.gateway.body.RequestFactsParser;
import llm.gateway.errors.AnthropicErrors;
import llm.gateway.meter.JsonUsageParser;
import llm.gateway.meter.SseTeeParser;
import llm.gateway.meter.UsageSnapshot;
import llm.gateway.proxy.ForwardHeaders;
import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.ProviderResult;
import llm.gateway.proxy.ProviderUnavailableException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The /v1/messages request path (spec steps 1-9 minus routing/enforcement,
 * which arrive in phases 3-4): authenticate, authorize, tee, forward, stream
 * through, emit usage. The forwarded body is the exact byte array that
 * arrived.
 *
 * <p>The model allowlist check necessarily follows the tee/facts parse — the
 * requested model lives in the request body, so the spec's authorize step is
 * re-ordered by mechanics, not by choice.
 *
 * <p>Every request that reaches the provider call — success, provider
 * unavailable, a connection dropping mid-stream, or a response that can no
 * longer be written because the client vanished — ends with exactly one
 * emitted {@link UsageEvent} and one {@code metrics.request(status)}
 * increment. Token counts come from the SSE tee (streaming) or the complete
 * body (non-streaming); both are zero when no bytes ever arrived. Rejections
 * before the provider call (unknown key, model allowlist, body limits,
 * missing provider config) return early unmetered: nothing was forwarded, so
 * there is nothing to charge or count as a provider attempt.
 */
public final class MessagesHandler implements HttpHandler {

    private static final int COPY_BUFFER = 8192;
    private static final List<String> RESPONSE_HEADERS_PASSED =
            List.of("content-type", "request-id", "anthropic-version");

    private final KeyPolicySource authSource;
    private final ProviderConfig config;
    private final ProviderClient client;
    private final Metrics metrics;
    private final Consumer<UsageEvent> usageSink;

    public MessagesHandler(KeyPolicySource authSource, ProviderConfig config, ProviderClient client,
                           Metrics metrics, Consumer<UsageEvent> usageSink) {
        this.authSource = authSource;
        this.config = config;
        this.client = client;
        this.metrics = metrics;
        this.usageSink = usageSink;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        KeyPolicy policy = authSource.lookup(bearerToken(exchange)).orElse(null);
        if (policy == null) {
            respond(exchange, 401, AnthropicErrors.unauthorized());
            return;
        }
        RequestBodyTee.TeeResult tee;
        try {
            tee = RequestBodyTee.read(exchange.getRequestBody());
        } catch (IOException e) {
            respond(exchange, 400, AnthropicErrors.badRequest("unreadable request body"));
            return;
        }
        if (tee.truncated()) {
            respond(exchange, 413, AnthropicErrors.requestTooLarge());
            return;
        }
        RequestFacts facts = RequestFactsParser.parse(tee.body()).orElse(null);
        if (facts == null) {
            respond(exchange, 400, AnthropicErrors.badRequest("body must be a JSON object with a model field"));
            return;
        }
        if (!policy.modelAllowlist().contains("*")
                && !policy.modelAllowlist().contains(facts.model())) {
            respond(exchange, 403, AnthropicErrors.permissionDenied(
                    "model " + facts.model() + " is not allowed for this key"));
            return;
        }
        if (config.apiKey() == null || config.apiKey().isBlank()) {
            // Fail-closed (D11): a missing provider key is a route refusal, never a silent fallback.
            respond(exchange, 502, AnthropicErrors.apiError("provider not configured: " + config.name()));
            return;
        }

        long start = System.nanoTime();
        long ttftMs = -1;
        int status = 502; // intended status if we never learn the provider's
        UsageSnapshot snapshot = UsageSnapshot.ZERO;
        try {
            Map<String, String> forwardHeaders = new HashMap<>(ForwardHeaders.build(exchange.getRequestHeaders()));
            forwardHeaders.put("authorization", "Bearer " + config.apiKey());
            ProviderResult result = client.send(config.endpoint(), tee.body(), forwardHeaders);
            status = result.status();

            exchange.getResponseHeaders().set("content-type",
                    result.headers().getOrDefault("content-type", List.of("application/json")).get(0));
            result.headers().forEach((name, values) -> {
                if (RESPONSE_HEADERS_PASSED.contains(name.toLowerCase()) && !values.isEmpty()) {
                    exchange.getResponseHeaders().put(name, values);
                }
            });
            boolean stream = facts.stream();
            SseTeeParser sseTee = new SseTeeParser();
            ByteArrayOutputStream fullBody = stream ? null : new ByteArrayOutputStream();
            // The provider body is the outermost resource: when the client
            // vanished before the status line could be written, closing it
            // here is what returns the provider connection to the pool —
            // otherwise it is orphaned until GC.
            try (InputStream in = result.body()) {
                exchange.sendResponseHeaders(status, 0);
                if (stream) {
                    metrics.streamsActive(true);
                }
                try (OutputStream out = exchange.getResponseBody()) {
                    byte[] chunk = new byte[COPY_BUFFER];
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        if (ttftMs < 0) {
                            ttftMs = elapsedMs(start);
                        }
                        out.write(chunk, 0, n);
                        out.flush();
                        if (stream) {
                            sseTee.feed(chunk, n);
                        } else {
                            fullBody.write(chunk, 0, n);
                        }
                    }
                } catch (IOException e) {
                    // Either side dropped mid-stream, after the status line was
                    // already sent — nothing can be added to the response. Fall
                    // through and meter whatever the tee captured so the request
                    // still ends with exactly one usage event.
                } finally {
                    if (stream) {
                        metrics.streamsActive(false);
                    }
                }
            }
            snapshot = stream ? sseTee.snapshot() : parseLenient(fullBody.toByteArray());
        } catch (ProviderUnavailableException e) {
            status = 502;
            respondQuietly(exchange, 502, AnthropicErrors.apiError("provider unreachable"));
            // snapshot stays ZERO: no bytes ever arrived from the provider.
        } finally {
            // Exactly-once metering for every request that reached the forward
            // attempt, even when the response could not be written (client
            // vanished mid-call, provider unreachable, socket died) — the
            // client is gone, but the meter must not be.
            metrics.request(status);
            emitUsage(facts, policy, snapshot, status, ttftMs, elapsedMs(start));
        }
    }

    /** The token after "Bearer " in the Authorization header, or "" when the
     *  header or scheme is absent — an empty lookup result is the 401 path. */
    private static String bearerToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
    }

    private void emitUsage(RequestFacts facts, KeyPolicy policy, UsageSnapshot snapshot, int status,
                           long ttftMs, long latencyMs) {
        UsageEvent event = new UsageEvent(
                String.valueOf(policy.keyId()), SessionIds.fromUserId(facts.userId()),
                facts.model(), facts.model(), config.name(),
                snapshot.inputTokens(), snapshot.outputTokens(),
                snapshot.cacheCreationTokens(), snapshot.cacheReadTokens(),
                ttftMs, latencyMs, status, "home", Instant.now());
        usageSink.accept(event);
        metrics.usageEvent();
    }

    private static UsageSnapshot parseLenient(byte[] completeBody) {
        try {
            return JsonUsageParser.parse(completeBody);
        } catch (UncheckedIOException e) {
            // Metering is best-effort on top of opaque pass-through bytes
            // (D7): an unparseable provider body meters zeros rather than
            // skipping the request's single usage event.
            return UsageSnapshot.ZERO;
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void respondQuietly(HttpExchange exchange, int status, byte[] body) {
        try {
            respond(exchange, status, body);
        } catch (IOException e) {
            // The client is already gone; the request is still metered by
            // handle()'s finally, so this write failure needs no propagation.
        }
    }
}
