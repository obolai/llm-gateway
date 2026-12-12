package llm.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import llm.contract.KeyPolicy;
import llm.contract.ModelRegistry;
import llm.contract.PriceEntry;
import llm.contract.UsageEvent;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.body.DebugBodies;
import llm.gateway.body.RequestFacts;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.Money;
import llm.gateway.errors.AnthropicErrors;
import llm.gateway.meter.JsonUsageParser;
import llm.gateway.meter.SseTeeParser;
import llm.gateway.meter.UsageSnapshot;
import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderResult;
import llm.gateway.proxy.Providers;
import llm.gateway.proxy.ProviderUnavailableException;
import llm.gateway.route.Breakers;
import llm.gateway.route.RouteAttempt;
import llm.log.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Stream;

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
 * increment. A key with a budget also has its reservation corrected on the
 * same path: the flat estimate the admission took out becomes what the
 * served model actually cost. Rejections before the first provider call
 * (unknown key, unknown model, model allowlist, rate and budget caps, body
 * limits, no configured provider) return early unmetered: nothing was
 * forwarded, so there is nothing to charge or count.
 *
 * <p>However a request ends, it leaves exactly one {@code request} log line.
 * {@link #handle} writes it; {@link #serve} reports how the request ended, or
 * throws. Along the way, whatever the request line cannot say is written
 * through the same request logger, so every such line carries the request id:
 * a hop that failed and was moved past, a circuit that opened or closed, a
 * response whose usage could not be read.
 */
public final class MessagesHandler implements HttpHandler {

    private static final int COPY_BUFFER = 8192;
    private static final List<String> RESPONSE_HEADERS_PASSED =
            List.of("content-type", "request-id", "anthropic-version");

    private final RequestAdmission admission;
    private final ProviderForwarder forwarder;
    private final ModelRegistry registry;
    private final Enforcement enforcement;
    private final Metrics metrics;
    private final Consumer<UsageEvent> usageSink;
    private final DebugBodies debugBodies;
    private final Log log;

    /** The default wiring: body debugging off, as the switch ships. */
    public MessagesHandler(KeyPolicySource authSource, ModelRegistry registry, Providers providers,
                           ProviderClient client, Breakers breakers, Metrics metrics,
                           Enforcement enforcement, Consumer<UsageEvent> usageSink, Log log) {
        this(authSource, registry, providers, client, breakers, metrics, enforcement, usageSink,
                new DebugBodies(false), log);
    }

    public MessagesHandler(KeyPolicySource authSource, ModelRegistry registry, Providers providers,
                           ProviderClient client, Breakers breakers, Metrics metrics,
                           Enforcement enforcement, Consumer<UsageEvent> usageSink,
                           DebugBodies debugBodies, Log log) {
        this.admission = new RequestAdmission(authSource, registry, providers, breakers, enforcement);
        this.forwarder = new ProviderForwarder(client, breakers, metrics);
        this.registry = registry;
        this.enforcement = enforcement;
        this.metrics = metrics;
        this.usageSink = usageSink;
        this.debugBodies = debugBodies;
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
            RequestLine.write(requestLog, method, path, e.outcome(), RequestLine.elapsedMs(arrival));
            throw e.cause();
        } catch (IOException e) {
            // The client left before an answer could be written. Nothing can be
            // added to the response; the request still leaves its line.
            RequestLine.write(requestLog, method, path, RequestOutcome.disconnected(exchange, context, e),
                    RequestLine.elapsedMs(arrival));
            throw e;
        } catch (RuntimeException e) {
            RequestLine.write(requestLog, method, path, RequestOutcome.crashed(exchange, context, e),
                    RequestLine.elapsedMs(arrival));
            throw e;
        }
        RequestLine.write(requestLog, method, path, outcome, RequestLine.elapsedMs(arrival));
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
        return switch (admission.admit(exchange, context)) {
            case Refused refused -> refused.outcome();
            case Admitted admitted -> forward(exchange, admitted, requestLog);
        };
    }

    /**
     * Forwards an admitted request, streams the provider's answer back to the
     * client, meters the request exactly once whatever happens on the way,
     * and corrects whatever budget the admission reserved.
     */
    private RequestOutcome forward(HttpExchange exchange, Admitted admitted, Log requestLog)
            throws IOException {
        RequestContext context = admitted.context();
        RequestFacts facts = admitted.facts();
        boolean stream = facts.stream();
        // Logged before the first attempt, once per admitted request: the body
        // as the client wrote it, and only through the request logger, so the
        // line joins the request's own trace.
        debugBodies.requestBody(requestLog, admitted.body());
        // The usage record's clock starts here, as it always has: time to first
        // byte and latency describe the provider, not the key lookup or the
        // client's upload.
        long forwardStart = System.nanoTime();
        // If the last hop dies at connection level, the meter still names it —
        // and the loop gives up only on its last hop, so by then every planned
        // hop was dialled.
        RouteAttempt served = admitted.attempts().getLast();
        int attemptsMade = admitted.attempts().size();
        int status = 502; // intended status if we never learn the provider's
        Copied answer = Copied.nothing();
        UsageSnapshot snapshot = UsageSnapshot.ZERO;
        ProviderUnavailableException unreachable = null;
        try {
            ProviderForwarder.Served outcome = forwarder.forward(exchange, admitted.body(), facts,
                    admitted.attempts(), requestLog);
            served = outcome.attempt();
            attemptsMade = outcome.attempts();
            status = outcome.result().status();
            // The provider body is the outermost resource: when the client
            // vanished before the status line could be written, closing it
            // here is what returns the provider connection to the pool —
            // otherwise it is orphaned until GC.
            try (InputStream in = outcome.result().body()) {
                answer = deliver(exchange, in, outcome, context, stream, forwardStart, requestLog);
            }
            // The usage is read only once the provider body is closed: a close
            // that fails leaves zeros metered, but what the copy measured stands.
            snapshot = answer.usage(stream);
        } catch (ProviderUnavailableException e) {
            status = 502;
            unreachable = e;
            respondQuietly(exchange, 502, AnthropicErrors.apiError("provider unreachable"));
            // snapshot stays ZERO: no bytes ever arrived from the provider.
        } finally {
            // The latency is read before the correction: the usage event
            // describes the provider, not the Redis round trip behind it.
            long latencyMs = RequestLine.elapsedMs(forwardStart);
            // The cost starts as the figure of a request nothing could price
            // and becomes whatever the correction computed by the time the
            // meter reads it: computed once, stamped once, and a correction
            // that cannot finish still leaves the meter that null.
            Long costMicros = null;
            // The correction goes first and metering rides the finally, so a
            // throwing sink cannot strand the reservation and a throwing
            // correction cannot starve the meter.
            try {
                costMicros = adjustBudget(admitted, served, snapshot, requestLog);
            } finally {
                meter(admitted, served, snapshot, status, answer.ttftMs(), latencyMs, costMicros);
            }
        }
        warnIfUsageUnreadable(requestLog, served, status, answer, snapshot);
        return ended(context, served, attemptsMade, status, unreachable, answer);
    }

    /**
     * Starts the client's response for the hop that answered and copies the
     * provider's body into it. A client that vanished before the status line
     * could be written leaves as a {@link ClientGone}, past the caller's
     * metering; closing the provider body is the caller's.
     */
    private Copied deliver(HttpExchange exchange, InputStream in, ProviderForwarder.Served outcome,
                           RequestContext context, boolean stream, long forwardStart, Log requestLog)
            throws IOException {
        ProviderResult result = outcome.result();
        int status = result.status();
        exchange.getResponseHeaders().set("content-type",
                result.headers().getOrDefault("content-type", List.of("application/json")).getFirst());
        result.headers().forEach((name, values) -> {
            if (RESPONSE_HEADERS_PASSED.contains(name.toLowerCase()) && !values.isEmpty()) {
                exchange.getResponseHeaders().put(name, values);
            }
        });
        try {
            exchange.sendResponseHeaders(status, 0);
        } catch (IOException e) {
            // The provider answered, but the client is already gone and
            // nothing can be written. What is known leaves with the
            // original failure, past the caller's metering: nothing has been
            // copied, so there is no first byte and no byte count yet.
            throw new ClientGone(RequestOutcome.served(context, outcome.attempt(), outcome.attempts(), status,
                    "client_disconnected", null, -1, 0), e);
        }
        if (stream) {
            metrics.streamsActive(true);
        }
        return copy(in, exchange, stream, forwardStart, requestLog);
    }

    /**
     * Copies the provider's bytes to the client as they arrive, keeping a tee
     * of what went by for usage. A copy that dies mid-stream is reported
     * rather than thrown: the caller still meters whatever the tee captured.
     */
    private Copied copy(InputStream in, HttpExchange exchange, boolean stream, long forwardStart,
                        Log requestLog) {
        SseTeeParser sseTee = new SseTeeParser();
        ByteArrayOutputStream fullBody = stream ? null : new ByteArrayOutputStream();
        DebugBodies.Capture debugCapture = debugBodies.responseCapture();
        long ttftMs = -1;
        long responseBytes = 0;
        boolean completed = false;
        boolean streamCut = false;
        try (OutputStream out = exchange.getResponseBody()) {
            byte[] chunk = new byte[COPY_BUFFER];
            int n;
            while ((n = in.read(chunk)) != -1) {
                if (ttftMs < 0) {
                    ttftMs = RequestLine.elapsedMs(forwardStart);
                }
                out.write(chunk, 0, n);
                out.flush();
                if (stream) {
                    sseTee.feed(chunk, n);
                } else {
                    fullBody.write(chunk, 0, n);
                }
                debugCapture.write(chunk, n);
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
            // Response completion: one debug line for whatever the copy kept,
            // written here so a cut stream is logged exactly as a whole one is.
            debugCapture.emit(requestLog);
        }
        return new Copied(sseTee, fullBody, ttftMs, responseBytes, completed, streamCut);
    }

    /**
     * What copying the provider's answer to the client kept and measured: the
     * tee the usage is read from once the copy is over, the time to first byte
     * (-1 when never measured), how many bytes were written, whether the copy
     * ran to the provider's end, and whether it died mid-stream instead.
     */
    private record Copied(SseTeeParser sseTee, ByteArrayOutputStream fullBody, long ttftMs, long responseBytes,
                          boolean completed, boolean streamCut) {

        /** Before the first byte is copied — and all that is known when no provider answered. */
        static Copied nothing() {
            return new Copied(new SseTeeParser(), new ByteArrayOutputStream(), -1, 0, false, false);
        }

        /** The usage the copy kept: the stream's events', or the whole body's. */
        UsageSnapshot usage(boolean stream) {
            return stream ? sseTee.snapshot() : parseLenient(fullBody.toByteArray());
        }
    }

    /**
     * A complete 2xx answer whose usage could not be read is metered as zeros
     * while its request line reads as a clean success, so this WARN is the
     * only trace of the under-metering. A cut stream's zeros are expected —
     * its request line already says why — so only an answer that arrived in
     * full qualifies.
     */
    private static void warnIfUsageUnreadable(Log requestLog, RouteAttempt served, int status, Copied answer,
                                              UsageSnapshot snapshot) {
        if (answer.completed() && status >= 200 && status < 300 && UsageSnapshot.ZERO.equals(snapshot)) {
            requestLog.warn("usage_unparseable", "provider", served.provider());
        }
    }

    /**
     * Why the request ended as it did. A cut stream outranks the status line
     * that was already sent, an unreachable provider outranks the 502 standing
     * in for its answer, and any other non-2xx is the provider's own answer,
     * passed through as it came — a 3xx from a misconfigured endpoint included.
     */
    private static RequestOutcome ended(RequestContext context, RouteAttempt served, int attemptsMade, int status,
                                        ProviderUnavailableException unreachable, Copied answer) {
        String reason = null;
        String detail = null;
        if (answer.streamCut()) {
            reason = "stream_aborted";
        } else if (unreachable != null) {
            reason = "provider_unreachable";
            detail = unreachable.getMessage();
        } else if (status >= 300) {
            reason = "upstream_status";
        }
        return RequestOutcome.served(context, served, attemptsMade, status, reason, detail,
                answer.ttftMs(), answer.responseBytes());
    }

    /**
     * Exactly-once metering for every request that reached the forward
     * attempt, even when the response could not be written (client
     * vanished mid-call, provider unreachable, socket died) — the
     * client is gone, but the meter must not be: one request increment
     * by status, and one usage event stamped with the cost the
     * correction computed.
     */
    private void meter(Admitted admitted, RouteAttempt served, UsageSnapshot snapshot,
                       int status, long ttftMs, long latencyMs, Long costMicros) {
        metrics.request(status);
        RequestContext context = admitted.context();
        RequestFacts facts = admitted.facts();
        UsageEvent event = new UsageEvent(
                String.valueOf(admitted.policy().keyId()), SessionIds.fromUserId(facts.userId()),
                facts.model(), served.modelId(), served.provider(),
                snapshot.inputTokens(), snapshot.outputTokens(),
                snapshot.cacheCreationTokens(), snapshot.cacheReadTokens(),
                ttftMs, latencyMs, status, served.routeReason(), Instant.now(),
                admitted.policy().teamId(), costMicros, registry.version(), context.requestId());
        usageSink.accept(event);
        metrics.usageEvent();
    }

    /**
     * Corrects the budget a served request reserved and reports what the
     * response cost: the flat estimate the admission check took out is
     * replaced by the actual, priced per token kind under the model that
     * served it — after a failover, that hop's prices, because its model
     * generated the tokens. Usage of zero prices to zero, which returns the
     * whole estimate: an abandoned request must not eat budget. The
     * correction rides the same post-response path as the usage event, so
     * nothing it does can reach the answer the client already has.
     *
     * <p>The return value is what the usage event stamps — computed here,
     * once, and carried to the meter rather than computed again: the actual
     * when the serving row priced the request, null when no row could. A key
     * without a budget is still billed in the ledger for what its requests
     * cost; only a row that cannot price leaves the cost null.
     */
    private Long adjustBudget(Admitted admitted, RouteAttempt served, UsageSnapshot snapshot,
                              Log requestLog) {
        KeyPolicy policy = admitted.policy();
        PriceEntry price = registry.prices().get(served.modelId().toLowerCase(Locale.ROOT));
        String skipReason = null;
        long actualMicros = 0;
        if (price == null) {
            // The codec prices every registry id, not the provider-side
            // model id this lookup keys on; skipping leaves the estimate
            // reserved — the conservative side — and says so.
            skipReason = "served model has no price entry";
        } else if (!billable(price)) {
            // A rate that is negative or not finite cannot price anything: it
            // would credit the key beyond its reservation or bill nothing at
            // all, so it is refused exactly as a missing row is.
            skipReason = "price row is negative or not finite";
        } else {
            try {
                actualMicros = actualMicros(snapshot, price);
            } catch (ArithmeticException e) {
                // A cost that does not fit a long is not a cost the counters
                // can hold: skipping leaves the reservation standing, never
                // a credit.
                skipReason = "actual cost does not fit a long";
            }
        }
        if (policy.dailyBudgetCents() <= 0 && policy.monthlyBudgetCents() <= 0) {
            // Nothing was reserved, so there is nothing to correct — but the
            // cost the row did price is still what the event stamps.
            return skipReason == null ? actualMicros : null;
        }
        if (skipReason != null) {
            skipCorrection(policy, served, requestLog, skipReason);
            return null;
        }
        // A Redis failure inside adjust is logged and counted there, never
        // thrown: the reservation then stays standing, wrong by one estimate.
        enforcement.adjust(policy, admitted.reservedAt(), actualMicros);
        return actualMicros;
    }

    /**
     * What the response cost under the served row: each token kind priced,
     * then the four summed. Throws when the arithmetic cannot hold the
     * result — an overflowing term saturates and a wrapped sum is a credit.
     */
    private static long actualMicros(UsageSnapshot snapshot, PriceEntry price) {
        long input = Money.costMicrosExact(snapshot.inputTokens(), price.input().doubleValue());
        long output = Money.costMicrosExact(snapshot.outputTokens(), price.output().doubleValue());
        long cacheWrite = Money.costMicrosExact(snapshot.cacheCreationTokens(), price.cacheWrite().doubleValue());
        long cacheRead = Money.costMicrosExact(snapshot.cacheReadTokens(), price.cacheRead().doubleValue());
        return Math.addExact(Math.addExact(input, output), Math.addExact(cacheWrite, cacheRead));
    }

    /**
     * True when every rate on the row can be billed. A negative rate would
     * hand budget back and a rate that is not finite would bill nothing or
     * overflow, so neither may reach the correction.
     */
    private static boolean billable(PriceEntry price) {
        return Stream.of(price.input(), price.output(), price.cacheWrite(), price.cacheRead())
                .allMatch(rate -> rate.signum() >= 0 && Double.isFinite(rate.doubleValue()));
    }

    /** Leaves the reservation standing and says why: counted, logged, and never a reason to fail the answer. */
    private void skipCorrection(KeyPolicy policy, RouteAttempt served, Log requestLog, String reason) {
        metrics.budgetAdjustFailure();
        requestLog.warn("budget_adjust_failed", "keyId", policy.keyId(),
                "providerModel", served.modelId(), "reason", reason);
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

    private static void respondQuietly(HttpExchange exchange, int status, byte[] body) {
        try {
            RequestOutcome.respond(exchange, status, body);
        } catch (IOException e) {
            // The client is already gone; the request is still metered by the
            // forward's finally block, so this write failure needs no propagation.
        }
    }
}
