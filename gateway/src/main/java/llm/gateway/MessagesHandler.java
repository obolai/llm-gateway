package llm.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import llm.contract.KeyPolicy;
import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;
import llm.contract.UsageEvent;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.body.DuplicateModelFieldException;
import llm.gateway.body.ModelSplice;
import llm.gateway.body.RequestBodyTee;
import llm.gateway.body.RequestFacts;
import llm.gateway.body.RequestFactsParser;
import llm.gateway.errors.AnthropicErrors;
import llm.gateway.meter.JsonUsageParser;
import llm.gateway.meter.SseTeeParser;
import llm.gateway.meter.UsageSnapshot;
import llm.gateway.proxy.ForwardHeaders;
import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderResult;
import llm.gateway.proxy.Providers;
import llm.gateway.proxy.ProviderUnavailableException;
import llm.gateway.route.Breakers;
import llm.gateway.route.RouteAttempt;
import llm.gateway.route.RoutePlanner;
import llm.gateway.route.RouteRefusedException;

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
 * The /v1/messages request path: authenticate, authorize, tee, resolve the
 * model through the registry, route with at most one failover hop, stream
 * through, emit usage. The forwarded body is the exact byte array that
 * arrived, except when routing re-addresses it to a different provider model
 * — then the model value is the only bytes that change.
 *
 * <p>Every request that reaches a provider call — success, provider
 * unavailable, a connection dropping mid-stream, or a response that can no
 * longer be written because the client vanished — ends with exactly one
 * emitted {@link UsageEvent} and one {@code metrics.request(status)}
 * increment. Rejections before the first provider call (unknown key, unknown
 * model, model allowlist, body limits, no configured provider) return early
 * unmetered: nothing was forwarded, so there is nothing to charge or count.
 */
public final class MessagesHandler implements HttpHandler {

    private static final int COPY_BUFFER = 8192;
    private static final List<String> RESPONSE_HEADERS_PASSED =
            List.of("content-type", "request-id", "anthropic-version");
    /** Provider statuses worth one more attempt elsewhere; anything else is a
     * real answer (4xx included — the provider is healthy, the request is not).
     * 429 and the whole 5xx class say "try another provider"; 529 in
     * particular is the overloaded shape failover exists for. */
    private static boolean retryable(int status) {
        return status == 429 || (status >= 500 && status <= 599);
    }

    private final KeyPolicySource authSource;
    private final ModelRegistry registry;
    private final RoutePlanner planner;
    private final ProviderClient client;
    private final Breakers breakers;
    private final Metrics metrics;
    private final Consumer<UsageEvent> usageSink;

    public MessagesHandler(KeyPolicySource authSource, ModelRegistry registry, Providers providers,
                           ProviderClient client, Breakers breakers, Metrics metrics,
                           Consumer<UsageEvent> usageSink) {
        this.authSource = authSource;
        this.registry = registry;
        this.planner = new RoutePlanner(registry, providers, breakers);
        this.client = client;
        this.breakers = breakers;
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
        RequestFacts facts;
        try {
            facts = RequestFactsParser.parse(tee.body()).orElse(null);
        } catch (DuplicateModelFieldException e) {
            respond(exchange, 400, AnthropicErrors.badRequest(
                    "request body must carry exactly one model field"));
            return;
        }
        if (facts == null) {
            respond(exchange, 400, AnthropicErrors.badRequest("body must be a JSON object with a model field"));
            return;
        }
        ModelEntry entry = planner.resolve(facts.model());
        if (entry == null) {
            respond(exchange, 404, AnthropicErrors.badRequest(
                    "model " + facts.model() + " is not available on this gateway"));
            return;
        }
        // An alias is authorized by what it serves: when its model id names
        // another registry entry, that entry's id is what the allowlist must
        // contain — aliases inherit their target's permission and can never
        // widen it.
        String authorizedModel = registry.resolve(entry.modelId()).map(ModelEntry::id)
                .orElse(entry.id());
        if (!policy.modelAllowlist().contains("*")
                && !policy.modelAllowlist().contains(authorizedModel)) {
            respond(exchange, 403, AnthropicErrors.permissionDenied(
                    "model " + authorizedModel + " is not allowed for this key"));
            return;
        }
        List<RouteAttempt> attempts;
        try {
            attempts = planner.plan(facts.model());
        } catch (RouteRefusedException e) {
            // The refusal reason names the missing provider — operator
            // knowledge for the server log, never the client's body.
            System.err.println("route refused: " + e.getMessage());
            respond(exchange, 502, AnthropicErrors.apiError(
                    "no provider is available to serve this model"));
            return;
        }

        long start = System.nanoTime();
        long ttftMs = -1;
        int status = 502; // intended status if we never learn the provider's
        UsageSnapshot snapshot = UsageSnapshot.ZERO;
        // If the last hop dies at connection level, the meter still names it.
        RouteAttempt served = attempts.get(attempts.size() - 1);
        try {
            Served outcome = forwardWithFailover(exchange, tee.body(), facts, attempts);
            served = outcome.attempt();
            ProviderResult result = outcome.result();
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
            emitUsage(facts, policy, served, snapshot, status, ttftMs, elapsedMs(start));
        }
    }

    /** Which hop answered, with its response. */
    private record Served(RouteAttempt attempt, ProviderResult result) {
    }

    /**
     * Runs the planned attempts in order and returns the hop that answered
     * with its response. An attempt whose status is retryable (or whose
     * connection failed) moves to the next hop after telling the breaker; the
     * last attempt's response is final and passes through verbatim, whatever
     * it says. The body bytes are re-addressed to each hop's provider model —
     * the model value is the only field that ever changes, and it changes
     * nothing when client and provider spellings already match ignoring case.
     */
    private Served forwardWithFailover(HttpExchange exchange, byte[] body, RequestFacts facts,
                                       List<RouteAttempt> attempts)
            throws IOException {
        for (int i = 0; i < attempts.size(); i++) {
            RouteAttempt attempt = attempts.get(i);
            byte[] forwardBody = facts.model().equalsIgnoreCase(attempt.modelId())
                    ? body
                    : ModelSplice.rewrite(body, attempt.modelId());
            Map<String, String> forwardHeaders = new HashMap<>(ForwardHeaders.build(exchange.getRequestHeaders()));
            forwardHeaders.put("authorization", "Bearer " + attempt.config().apiKey());
            ProviderResult result;
            try {
                result = client.send(attempt.config().endpoint(), forwardBody, forwardHeaders);
            } catch (ProviderUnavailableException e) {
                breakers.forProvider(attempt.provider()).recordFailure();
                if (i == attempts.size() - 1) {
                    throw e;
                }
                continue;
            }
            boolean retryable = retryable(result.status());
            if (retryable && i < attempts.size() - 1) {
                result.body().close(); // release the pooled connection before moving on
                breakers.forProvider(attempt.provider()).recordFailure();
                continue;
            }
            if (retryable) {
                breakers.forProvider(attempt.provider()).recordFailure();
            } else {
                breakers.forProvider(attempt.provider()).recordSuccess();
            }
            return new Served(attempt, result);
        }
        throw new IllegalStateException("planner produced no usable attempt");
    }

    /** The token after "Bearer " in the Authorization header, or "" when the
     * header or scheme is absent — an empty lookup result is the 401 path. */
    private static String bearerToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
    }

    private void emitUsage(RequestFacts facts, KeyPolicy policy, RouteAttempt served, UsageSnapshot snapshot,
                           int status, long ttftMs, long latencyMs) {
        UsageEvent event = new UsageEvent(
                String.valueOf(policy.keyId()), SessionIds.fromUserId(facts.userId()),
                facts.model(), served.modelId(), served.provider(),
                snapshot.inputTokens(), snapshot.outputTokens(),
                snapshot.cacheCreationTokens(), snapshot.cacheReadTokens(),
                ttftMs, latencyMs, status, served.routeReason(), Instant.now());
        usageSink.accept(event);
        metrics.usageEvent();
    }

    private static UsageSnapshot parseLenient(byte[] completeBody) {
        try {
            return JsonUsageParser.parse(completeBody);
        } catch (UncheckedIOException e) {
            // Metering is best-effort on top of opaque pass-through bytes:
            // an unparseable provider body meters zeros rather than skipping
            // the request's single usage event.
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
