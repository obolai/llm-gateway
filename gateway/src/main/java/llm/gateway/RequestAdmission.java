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
import llm.gateway.errors.AnthropicErrors;
import llm.gateway.proxy.ForwardHeaders;
import llm.gateway.proxy.Providers;
import llm.gateway.route.Breakers;
import llm.gateway.route.RouteAttempt;
import llm.gateway.route.RoutePlanner;
import llm.gateway.route.RouteRefusedException;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Decides whether a request may be forwarded, and answers the client itself
 * when it may not. A request is taken in — its key identified, its body read
 * under the size cap — then read for its model, checked against the key's
 * allowlist, and routed. The first step that refuses ends the request with an
 * Anthropic-shaped answer, and nothing is forwarded.
 */
final class RequestAdmission {

    private final KeyPolicySource authSource;
    private final ModelRegistry registry;
    private final RoutePlanner planner;

    RequestAdmission(KeyPolicySource authSource, ModelRegistry registry, Providers providers, Breakers breakers) {
        this.authSource = authSource;
        this.registry = registry;
        this.planner = new RoutePlanner(registry, providers, breakers);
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
        List<RouteAttempt> attempts;
        try {
            attempts = planner.plan(facts.model());
        } catch (RouteRefusedException e) {
            // The refusal reason names the missing provider — operator
            // knowledge for the request line's detail, never the client's body.
            return new Refused(RequestOutcome.rejected(exchange, 502, AnthropicErrors.apiError(
                    "no provider is available to serve this model"), "route_refused", context, e));
        }
        return new Admitted(context, received.policy(), facts, received.body(), attempts);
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
