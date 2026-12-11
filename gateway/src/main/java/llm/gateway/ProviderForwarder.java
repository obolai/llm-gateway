package llm.gateway;

import com.sun.net.httpserver.HttpExchange;
import llm.gateway.body.ModelSplice;
import llm.gateway.body.RequestFacts;
import llm.gateway.proxy.ForwardHeaders;
import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderResult;
import llm.gateway.proxy.ProviderUnavailableException;
import llm.gateway.route.Breakers;
import llm.gateway.route.CircuitBreaker;
import llm.gateway.route.RouteAttempt;
import llm.log.Log;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs the planned attempts in order and returns the hop that answered
 * with its response. An attempt whose status is retryable (or whose
 * connection failed) moves to the next hop after telling the breaker; the
 * last attempt's response is final and passes through verbatim, whatever
 * it says. The body bytes are re-addressed to each hop's provider model —
 * the model value is the only field that ever changes, and it changes
 * nothing when client and provider spellings already match ignoring case.
 *
 * <p>Every attempt leaves a DEBUG line through the request logger, a hop
 * that is moved past leaves a WARN one, and a breaker that changes state
 * says so here — one line and one counter increment per observable
 * transition, plus one line per probe result — the breaker itself stays
 * free of logging.
 */
final class ProviderForwarder {

    /** Provider statuses worth one more attempt elsewhere; anything else is a
     * real answer (4xx included — the provider is healthy, the request is not).
     * 429 and the whole 5xx class say "try another provider"; 529 in
     * particular is the overloaded shape failover exists for. */
    private static boolean retryable(int status) {
        return status == 429 || (status >= 500 && status <= 599);
    }

    /** Which hop answered, with its response, and how many provider calls it took. */
    record Served(RouteAttempt attempt, ProviderResult result, int attempts) {
    }

    private final ProviderClient client;
    private final Breakers breakers;
    private final Metrics metrics;

    ProviderForwarder(ProviderClient client, Breakers breakers, Metrics metrics) {
        this.client = client;
        this.breakers = breakers;
        this.metrics = metrics;
    }

    /** The hop that answered, after at most one failover; the last attempt's answer is final. */
    Served forward(HttpExchange exchange, byte[] body, RequestFacts facts,
                   List<RouteAttempt> attempts, Log requestLog)
            throws IOException {
        for (int i = 0; i < attempts.size(); i++) {
            RouteAttempt attempt = attempts.get(i);
            byte[] forwardBody = facts.model().equalsIgnoreCase(attempt.modelId())
                    ? body
                    : ModelSplice.rewrite(body, attempt.modelId());
            Map<String, String> forwardHeaders = new HashMap<>(ForwardHeaders.build(exchange.getRequestHeaders()));
            forwardHeaders.put("authorization", "Bearer " + attempt.config().apiKey());
            // Read before the send, so the attempt's line can say how long the send took.
            long attemptStart = System.nanoTime();
            ProviderResult result;
            try {
                result = client.send(attempt.config().endpoint(), forwardBody, forwardHeaders);
            } catch (ProviderUnavailableException e) {
                String error = describe(e);
                attemptFinished(requestLog, attempt, i + 1, null, error, attemptStart);
                reportFailure(attempt.provider(), requestLog);
                if (i == attempts.size() - 1) {
                    throw e;
                }
                attemptFailed(requestLog, attempt, i + 1, null, error);
                continue;
            }
            attemptFinished(requestLog, attempt, i + 1, result.status(), null, attemptStart);
            boolean retryable = retryable(result.status());
            if (retryable && i < attempts.size() - 1) {
                result.body().close(); // release the pooled connection before moving on
                reportFailure(attempt.provider(), result.status(), requestLog);
                attemptFailed(requestLog, attempt, i + 1, result.status(), null);
                continue;
            }
            if (retryable) {
                reportFailure(attempt.provider(), result.status(), requestLog);
            } else {
                reportSuccess(attempt.provider(), requestLog);
            }
            return new Served(attempt, result, i + 1);
        }
        throw new IllegalStateException("planner produced no usable attempt");
    }

    /**
     * Counts a failure the provider answered with a status — a 429 parks in
     * the escalating backoff, every other status keeps the ordinary count —
     * and says what changed.
     */
    private void reportFailure(String provider, int status, Log requestLog) {
        CircuitBreaker breaker = breakers.forProvider(provider);
        String before = breaker.state();
        breaker.recordFailure(status);
        announced(provider, breaker, before, false, requestLog);
    }

    /** Counts a failure of the dial itself: no status exists to classify. */
    private void reportFailure(String provider, Log requestLog) {
        CircuitBreaker breaker = breakers.forProvider(provider);
        String before = breaker.state();
        breaker.recordFailure();
        announced(provider, breaker, before, false, requestLog);
    }

    /** Counts a success — one of the three that close, when a probe made it. */
    private void reportSuccess(String provider, Log requestLog) {
        CircuitBreaker breaker = breakers.forProvider(provider);
        String before = breaker.state();
        breaker.recordSuccess();
        announced(provider, breaker, before, true, requestLog);
    }

    /**
     * What a report did to the observable state, derived here because the
     * breaker owns the machine and nothing else. A report out of half-open
     * was a probe's: its result is a record of its own, counter included.
     * The admission that created the probe is the planner's to make and
     * yours to see only through this report — a probe that never reports
     * counts nothing, by construction.
     */
    private void announced(String provider, CircuitBreaker breaker, String before, boolean success,
                           Log requestLog) {
        CircuitBreaker.Snapshot after = breaker.snapshot();
        if ("half-open".equals(before)) {
            metrics.breakerTransition(provider, "half-open");
            requestLog.info("probe_result", "provider", provider,
                    "outcome", success ? "success" : "failure",
                    "streak", success ? closingStreak(after) : after.streak(),
                    "needed", CircuitBreaker.RECOVERY_PROBES);
        }
        if (before.equals(after.state())) {
            return;
        }
        switch (after.state()) {
            case "open" -> {
                metrics.breakerTransition(provider, "open");
                requestLog.warn("circuit_open", "provider", provider);
            }
            case "closed" -> {
                metrics.breakerTransition(provider, "closed");
                requestLog.info("circuit_close", "provider", provider);
            }
            case "backoff" -> {
                metrics.breakerTransition(provider, "backoff");
                requestLog.warn("backoff", "provider", provider, "until", after.backoffUntil().toString());
            }
            default -> {
                // No report lands in half-open; only the planner's admission does.
            }
        }
    }

    /** The streak a successful probe reached — the closing one reads as three,
     * the fresh closed state's zero notwithstanding. */
    private static int closingStreak(CircuitBreaker.Snapshot after) {
        return "closed".equals(after.state()) ? CircuitBreaker.RECOVERY_PROBES : after.streak();
    }

    /** Says a hop failed and another is tried: the status it answered with, or the failure of its dial. */
    private static void attemptFailed(Log requestLog, RouteAttempt attempt, int number,
                                      Integer upstreamStatus, String error) {
        requestLog.warn("attempt_failed", "provider", attempt.provider(),
                "providerModel", attempt.modelId(), "upstreamStatus", upstreamStatus, "error", error,
                "attempt", number);
    }

    /** The per-attempt line, written only at DEBUG — the level at which an operator opts into attempt timings. */
    private static void attemptFinished(Log requestLog, RouteAttempt attempt, int number,
                                        Integer status, String error, long attemptStart) {
        if (requestLog.isDebugEnabled()) {
            requestLog.debug("attempt_finished", "provider", attempt.provider(),
                    "providerModel", attempt.modelId(), "status", status, "error", error,
                    "attempt", number, "attemptMs", elapsedMs(attemptStart));
        }
    }

    /** A failure as one string — its class and message — so a hop that is moved past never drags a stack along. */
    private static String describe(Throwable failure) {
        return failure.getClass().getName() + ": " + failure.getMessage();
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
