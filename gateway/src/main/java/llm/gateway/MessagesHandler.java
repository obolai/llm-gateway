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
import llm.log.Log;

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
 *
 * <p>However a request ends, it leaves exactly one {@code request} log line.
 * {@link #handle} writes it; {@link #serve} reports how the request ended, or
 * throws.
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
    private final Log log;

    public MessagesHandler(KeyPolicySource authSource, ModelRegistry registry, Providers providers,
                           ProviderClient client, Breakers breakers, Metrics metrics,
                           Consumer<UsageEvent> usageSink, Log log) {
        this.authSource = authSource;
        this.registry = registry;
        this.planner = new RoutePlanner(registry, providers, breakers);
        this.client = client;
        this.breakers = breakers;
        this.metrics = metrics;
        this.usageSink = usageSink;
        this.log = log;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        // The request line measures the whole request, from its arrival.
        long arrival = System.nanoTime();
        RequestContext context = RequestContext.start();
        Log requestLog = log.with("requestId", context.requestId());
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        RequestOutcome outcome;
        try {
            outcome = serve(exchange, context, requestLog);
        } catch (ClientGone e) {
            RequestLine.write(requestLog, method, path, e.outcome(), elapsedMs(arrival));
            throw e.cause();
        } catch (IOException e) {
            // The client left before an answer could be written. Nothing can be
            // added to the response; the request still leaves its line.
            RequestLine.write(requestLog, method, path, disconnected(exchange, context, e), elapsedMs(arrival));
            throw e;
        } catch (RuntimeException e) {
            RequestLine.write(requestLog, method, path, crashed(exchange, context, e), elapsedMs(arrival));
            throw e;
        }
        RequestLine.write(requestLog, method, path, outcome, elapsedMs(arrival));
    }

    /**
     * The request path itself, reporting how the request ended. It learns about
     * the request as it goes and carries what it learned into the outcome;
     * {@code requestLog} is the logger every line about this request is
     * written through. The usage record is timed from the forward; the request
     * line, by the caller, from arrival.
     */
    private RequestOutcome serve(HttpExchange exchange, RequestContext context, Log requestLog)
            throws IOException {
        KeyPolicy policy = authSource.lookup(bearerToken(exchange)).orElse(null);
        if (policy == null) {
            return RequestOutcome.rejected(exchange, 401, AnthropicErrors.unauthorized(), "unknown_key", context);
        }
        context = context.identified(policy);
        RequestBodyTee.TeeResult tee;
        try {
            tee = RequestBodyTee.read(exchange.getRequestBody());
        } catch (IOException e) {
            return RequestOutcome.rejected(exchange, 400, AnthropicErrors.badRequest("unreadable request body"),
                    "unreadable_body", context);
        }
        if (tee.truncated()) {
            // An oversized body is dropped whole, so there is no byte count to report.
            return RequestOutcome.rejected(exchange, 413, AnthropicErrors.requestTooLarge(),
                    "body_too_large", context);
        }
        context = context.withBytes(tee.body().length);
        RequestFacts facts;
        try {
            facts = RequestFactsParser.parse(tee.body()).orElse(null);
        } catch (DuplicateModelFieldException e) {
            return RequestOutcome.rejected(exchange, 400, AnthropicErrors.badRequest(
                    "request body must carry exactly one model field"), "duplicate_model_field", context);
        }
        if (facts == null) {
            return RequestOutcome.rejected(exchange, 400,
                    AnthropicErrors.badRequest("body must be a JSON object with a model field"),
                    "model_field_missing", context);
        }
        context = context.withModel(facts.model(), facts.stream());
        ModelEntry entry = planner.resolve(facts.model());
        if (entry == null) {
            return RequestOutcome.rejected(exchange, 404, AnthropicErrors.badRequest(
                    "model " + facts.model() + " is not available on this gateway"), "unknown_model", context);
        }
        // An alias is authorized by what it serves: when its model id names
        // another registry entry, that entry's id is what the allowlist must
        // contain — aliases inherit their target's permission and can never
        // widen it.
        String authorizedModel = registry.resolve(entry.modelId()).map(ModelEntry::id)
                .orElse(entry.id());
        if (!policy.modelAllowlist().contains("*")
                && !policy.modelAllowlist().contains(authorizedModel)) {
            return RequestOutcome.rejected(exchange, 403, AnthropicErrors.permissionDenied(
                    "model " + authorizedModel + " is not allowed for this key"), "model_not_allowed", context);
        }
        List<RouteAttempt> attempts;
        try {
            attempts = planner.plan(facts.model());
        } catch (RouteRefusedException e) {
            // The refusal reason names the missing provider — operator
            // knowledge for the server log, never the client's body.
            System.err.println("route refused: " + e.getMessage());
            return RequestOutcome.rejected(exchange, 502, AnthropicErrors.apiError(
                    "no provider is available to serve this model"), "route_refused", context, e);
        }

        // The usage record's clock starts here, as it always has: time to first
        // byte and latency describe the provider, not the key lookup or the
        // client's upload.
        long forwardStart = System.nanoTime();
        long ttftMs = -1;
        int status = 502; // intended status if we never learn the provider's
        UsageSnapshot snapshot = UsageSnapshot.ZERO;
        // If the last hop dies at connection level, the meter still names it —
        // and the loop gives up only on its last hop, so by then every planned
        // hop was dialled.
        RouteAttempt served = attempts.getLast();
        int attemptsMade = attempts.size();
        ProviderUnavailableException unreachable = null;
        boolean streamCut = false;
        boolean completed = false;
        long responseBytes = 0;
        try {
            Served outcome = forwardWithFailover(exchange, tee.body(), facts, attempts);
            served = outcome.attempt();
            attemptsMade = outcome.attempts();
            ProviderResult result = outcome.result();
            status = result.status();

            exchange.getResponseHeaders().set("content-type",
                    result.headers().getOrDefault("content-type", List.of("application/json")).getFirst());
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
                try {
                    exchange.sendResponseHeaders(status, 0);
                } catch (IOException e) {
                    // The provider answered, but the client is already gone and
                    // nothing can be written. What is known leaves with the
                    // original failure, past the metering below.
                    throw new ClientGone(servedOutcome(context, served, attemptsMade, status,
                            "client_disconnected", null, ttftMs, responseBytes), e);
                }
                if (stream) {
                    metrics.streamsActive(true);
                }
                try (OutputStream out = exchange.getResponseBody()) {
                    byte[] chunk = new byte[COPY_BUFFER];
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        if (ttftMs < 0) {
                            ttftMs = elapsedMs(forwardStart);
                        }
                        out.write(chunk, 0, n);
                        out.flush();
                        if (stream) {
                            sseTee.feed(chunk, n);
                        } else {
                            fullBody.write(chunk, 0, n);
                        }
                        responseBytes += n;
                    }
                    completed = true;
                } catch (IOException e) {
                    // Either side dropped mid-stream, after the status line was
                    // already sent — nothing can be added to the response. Fall
                    // through and meter whatever the tee captured so the request
                    // still ends with exactly one usage event.
                    streamCut = true;
                } finally {
                    if (stream) {
                        metrics.streamsActive(false);
                    }
                }
            }
            snapshot = stream ? sseTee.snapshot() : parseLenient(fullBody.toByteArray());
        } catch (ProviderUnavailableException e) {
            status = 502;
            unreachable = e;
            respondQuietly(exchange, 502, AnthropicErrors.apiError("provider unreachable"));
            // snapshot stays ZERO: no bytes ever arrived from the provider.
        } finally {
            // Exactly-once metering for every request that reached the forward
            // attempt, even when the response could not be written (client
            // vanished mid-call, provider unreachable, socket died) — the
            // client is gone, but the meter must not be.
            metrics.request(status);
            emitUsage(context, facts, policy, served, snapshot, status, ttftMs, elapsedMs(forwardStart));
        }

        // Why the request ended as it did. A cut stream outranks the status
        // line that was already sent, an unreachable provider outranks the 502
        // standing in for its answer, and any other non-2xx is the provider's
        // own answer, passed through as it came — a 3xx from a misconfigured
        // endpoint included.
        String reason = null;
        String detail = null;
        if (streamCut) {
            reason = "stream_aborted";
        } else if (unreachable != null) {
            reason = "provider_unreachable";
            detail = unreachable.getMessage();
        } else if (status >= 300) {
            reason = "upstream_status";
        }
        return servedOutcome(context, served, attemptsMade, status, reason, detail, ttftMs, responseBytes);
    }

    /** Which hop answered, with its response, and how many provider calls it took. */
    private record Served(RouteAttempt attempt, ProviderResult result, int attempts) {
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
            return new Served(attempt, result, i + 1);
        }
        throw new IllegalStateException("planner produced no usable attempt");
    }

    /** The token after "Bearer " in the Authorization header, or "" when the
     * header or scheme is absent — an empty lookup result is the 401 path. */
    private static String bearerToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
    }

    private void emitUsage(RequestContext context, RequestFacts facts, KeyPolicy policy, RouteAttempt served,
                           UsageSnapshot snapshot, int status, long ttftMs, long latencyMs) {
        UsageEvent event = new UsageEvent(
                String.valueOf(policy.keyId()), SessionIds.fromUserId(facts.userId()),
                facts.model(), served.modelId(), served.provider(),
                snapshot.inputTokens(), snapshot.outputTokens(),
                snapshot.cacheCreationTokens(), snapshot.cacheReadTokens(),
                ttftMs, latencyMs, status, served.routeReason(), Instant.now(), context.requestId());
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

    /**
     * The outcome of a request that reached a provider hop. A time to first
     * byte that was never measured stays absent rather than reporting -1.
     */
    private static RequestOutcome servedOutcome(RequestContext context, RouteAttempt served, int attempts,
                                                Integer status, String reason, String detail,
                                                long ttftMs, long responseBytes) {
        return new RequestOutcome(context, status, reason, detail, null,
                served.provider(), served.modelId(), served.routeReason(), attempts,
                ttftMs < 0 ? null : ttftMs, responseBytes);
    }

    /**
     * The client left before an answer could be written. The status is the one
     * already sent, when one was; nothing else about the request was measured.
     */
    private static RequestOutcome disconnected(HttpExchange exchange, RequestContext context, IOException e) {
        int sent = exchange.getResponseCode();
        return new RequestOutcome(context, sent > 0 ? sent : null, "client_disconnected", e.toString(),
                null, null, null, null, 0, null, null);
    }

    /**
     * An exception escaped the request path. Reported with its stack, under
     * the status line already sent or a 500 when none was.
     */
    private static RequestOutcome crashed(HttpExchange exchange, RequestContext context, RuntimeException e) {
        int sent = exchange.getResponseCode();
        return new RequestOutcome(context, sent > 0 ? sent : 500, "internal_error", null, e,
                null, null, null, 0, null, null);
    }

    private static void respondQuietly(HttpExchange exchange, int status, byte[] body) {
        try {
            RequestOutcome.respond(exchange, status, body);
        } catch (IOException e) {
            // The client is already gone; the request is still metered by the
            // forward's finally block, so this write failure needs no propagation.
        }
    }
}
