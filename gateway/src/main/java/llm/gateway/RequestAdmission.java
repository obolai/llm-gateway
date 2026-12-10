package llm.gateway;

import com.sun.net.httpserver.HttpExchange;
import llm.contract.KeyPolicy;
import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.auth.PolicyLookupException;
import llm.gateway.body.DuplicateModelFieldException;
import llm.gateway.body.RequestBodyTee;
import llm.gateway.body.RequestFacts;
import llm.gateway.body.RequestFactsParser;
import llm.gateway.enforce.Allowed;
import llm.gateway.enforce.BudgetExceeded;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.EnforcementResult;
import llm.gateway.enforce.EnforcementUnavailable;
import llm.gateway.enforce.RateLimited;
import llm.gateway.errors.AnthropicErrors;
import llm.gateway.proxy.ForwardHeaders;
import llm.gateway.proxy.Providers;
import llm.gateway.route.Breakers;
import llm.gateway.route.RouteAttempt;
import llm.gateway.route.RoutePlanner;
import llm.gateway.route.RouteRefusedException;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Decides whether a request may be forwarded, and answers the client itself
 * when it may not. A request is taken in — its key identified, its body read
 * under the size cap — then read for its model, checked against the key's
 * allowlist, routed, and measured against the key's rate and budget caps.
 * The first step that refuses ends the request with an Anthropic-shaped
 * answer, and nothing is forwarded.
 */
final class RequestAdmission {

    private final KeyPolicySource authSource;
    private final ModelRegistry registry;
    private final RoutePlanner planner;
    private final Enforcement enforcement;

    RequestAdmission(KeyPolicySource authSource, ModelRegistry registry, Providers providers, Breakers breakers,
                     Enforcement enforcement) {
        this.authSource = authSource;
        this.registry = registry;
        this.planner = new RoutePlanner(registry, providers, breakers);
        this.enforcement = enforcement;
    }

    /** Takes the request in, then — once it is received — decides where it may go. */
    Admission admit(HttpExchange exchange, RequestContext context) throws IOException {
        return switch (authenticateAndRead(exchange, context)) {
            case Refused refused -> refused;
            case Received received -> route(exchange, received);
        };
    }

    /**
     * Identifies the key behind the bearer token, checks that the headers the
     * forward would carry can be sent, and reads the body in full.
     */
    private Intake authenticateAndRead(HttpExchange exchange, RequestContext context) throws IOException {
        KeyPolicy policy;
        try {
            policy = authSource.lookup(bearerToken(exchange)).orElse(null);
        } catch (PolicyLookupException e) {
            // The store could not be asked, which is no verdict on the key. The
            // client gets the same 401 an unknown key gets; the line carries the
            // failure itself, because this one is the gateway's own doing.
            return new Refused(RequestOutcome.rejectedWithStack(exchange, 401, AnthropicErrors.unauthorized(),
                    "policy_lookup_failed", context, e));
        }
        if (policy == null) {
            return new Refused(RequestOutcome.rejected(exchange, 401, AnthropicErrors.unauthorized(),
                    "unknown_key", context));
        }
        RequestContext identified = context.identified(policy);
        if (!forwardable(ForwardHeaders.build(exchange.getRequestHeaders()))) {
            // The HTTP client refuses such a value with an exception that
            // quotes it, and what a client wrote in a header has no place on
            // a log line. So the answer and the line both state the rule,
            // never the header.
            return new Refused(RequestOutcome.rejected(exchange, 400,
                    AnthropicErrors.badRequest("request headers contain characters that cannot be forwarded"),
                    "invalid_header", identified));
        }
        RequestBodyTee.TeeResult tee;
        try {
            tee = RequestBodyTee.read(exchange.getRequestBody());
        } catch (IOException e) {
            return new Refused(RequestOutcome.rejected(exchange, 400,
                    AnthropicErrors.badRequest("unreadable request body"), "unreadable_body", identified));
        }
        if (tee.truncated()) {
            // An oversized body is dropped whole, so there is no byte count to report.
            return new Refused(RequestOutcome.rejected(exchange, 413, AnthropicErrors.requestTooLarge(),
                    "body_too_large", identified));
        }
        return new Received(identified.withBytes(tee.body().length), policy, tee.body());
    }

    /** Reads the model the request asks for, checks it against the key's allowlist, and plans the hops. */
    private Admission route(HttpExchange exchange, Received received) throws IOException {
        RequestContext context = received.context();
        RequestFacts facts;
        try {
            facts = RequestFactsParser.parse(received.body()).orElse(null);
        } catch (DuplicateModelFieldException e) {
            return new Refused(RequestOutcome.rejected(exchange, 400, AnthropicErrors.badRequest(
                    "request body must carry exactly one model field"), "duplicate_model_field", context));
        }
        if (facts == null) {
            return new Refused(RequestOutcome.rejected(exchange, 400,
                    AnthropicErrors.badRequest("body must be a JSON object with a model field"),
                    "model_field_missing", context));
        }
        context = context.withModel(facts.model(), facts.stream());
        ModelEntry entry = planner.resolve(facts.model());
        if (entry == null) {
            return new Refused(RequestOutcome.rejected(exchange, 404, AnthropicErrors.badRequest(
                    "model " + facts.model() + " is not available on this gateway"), "unknown_model", context));
        }
        // An alias is authorized by what it serves: when its model id names
        // another registry entry, that entry's id is what the allowlist must
        // contain — aliases inherit their target's permission and can never
        // widen it.
        String authorizedModel = registry.resolve(entry.modelId()).map(ModelEntry::id)
                .orElse(entry.id());
        if (!received.policy().modelAllowlist().contains("*")
                && !received.policy().modelAllowlist().contains(authorizedModel)) {
            return new Refused(RequestOutcome.rejected(exchange, 403, AnthropicErrors.permissionDenied(
                    "model " + authorizedModel + " is not allowed for this key"), "model_not_allowed", context));
        }
        return planThenEnforce(exchange, context, received, facts);
    }

    /**
     * Plans the hops before asking enforcement: a request that cannot be
     * routed must never reserve anything, because the correction that would
     * return the reservation lives behind a forward that will never happen.
     */
    private Admission planThenEnforce(HttpExchange exchange, RequestContext context, Received received,
                                      RequestFacts facts) throws IOException {
        List<RouteAttempt> attempts;
        try {
            attempts = planner.plan(facts.model());
        } catch (RouteRefusedException e) {
            // The refusal reason names the missing provider — operator
            // knowledge for the request line's detail, never the client's body.
            return new Refused(RequestOutcome.rejected(exchange, 502, AnthropicErrors.apiError(
                    "no provider is available to serve this model"), "route_refused", context, e));
        }
        EnforcementResult verdict = enforcement.check(received.policy(), context.requestId());
        if (!(verdict instanceof Allowed allowed)) {
            return new Refused(refusal(exchange, verdict, context));
        }
        return new Admitted(context, received.policy(), facts, received.body(), attempts, allowed.reservedAt());
    }

    /**
     * The answer for a verdict that is not an admission. The verdicts the
     * client can act on — over its request rate, over a budget cap — answer
     * 429; a budget counter that could not be consulted answers 503, because
     * spend that cannot be checked must not be let through.
     */
    private static RequestOutcome refusal(HttpExchange exchange, EnforcementResult verdict,
                                          RequestContext context) throws IOException {
        if (verdict instanceof RateLimited limited) {
            // Both the body and the header say the same seconds, rounded up:
            // a partial second still means "not before the next one".
            long retrySeconds = (limited.retryAfterMs() + 999) / 1000;
            return RequestOutcome.rejected(exchange, 429, AnthropicErrors.rateLimited(
                    "rpm limit reached for this key, retry after " + retrySeconds + "s"),
                    "rate_limited", context, Map.of("Retry-After", Long.toString(retrySeconds)));
        }
        if (verdict instanceof BudgetExceeded budget) {
            return RequestOutcome.rejected(exchange, 429,
                    AnthropicErrors.rateLimited(capMessage(budget)), "budget_exceeded", context);
        }
        if (verdict instanceof EnforcementUnavailable) {
            return RequestOutcome.rejected(exchange, 503, AnthropicErrors.overloaded(
                    "rate limit and budget enforcement are unavailable, retry shortly"),
                    "enforcement_unavailable", context);
        }
        throw new IllegalStateException("an admitted request has no refusal: " + verdict);
    }

    /**
     * Which cap ran out, as the client reads it: the cap's dollar figure —
     * the counters hold micro-dollars, ten thousand of them to the cent —
     * and, for the key's own cap, when it resets.
     */
    private static String capMessage(BudgetExceeded budget) {
        long cents = budget.limitMicros() / 10_000;
        // The figure's shape is part of the interface — comma groups, dot
        // decimals — so the locale is pinned rather than taken from the JVM.
        String dollars = String.format(Locale.US, "%,.2f", cents / 100.0);
        return "team-monthly".equals(budget.which())
                ? "team monthly cap $" + dollars + " reached"
                : "daily cap $" + dollars + " reached, resets 00:00 UTC";
    }

    /** The token after "Bearer " in the Authorization header, or "" when the
     * header or scheme is absent — an empty lookup result is the 401 path. */
    private static String bearerToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
    }

    /**
     * True when every header value the forward would send is printable ASCII
     * or a tab. Anything else is refused here, where the client can still be
     * answered, rather than by the HTTP client, whose refusal quotes the value.
     */
    private static boolean forwardable(Map<String, String> forwardHeaders) {
        for (String value : forwardHeaders.values()) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if ((c < 0x20 || c > 0x7E) && c != '\t') {
                    return false;
                }
            }
        }
        return true;
    }
}
