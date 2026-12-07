package llm.gateway;

import llm.contract.KeyPolicy;
import llm.gateway.body.RequestFacts;
import llm.gateway.route.RouteAttempt;

import java.util.List;

/**
 * A request that may be forwarded, with everything the forward and the meter
 * need: the context as known so far, the key, the fields read from the body,
 * the body itself, and the hops to send it to, in order.
 */
record Admitted(RequestContext context, KeyPolicy policy, RequestFacts facts, byte[] body,
                List<RouteAttempt> attempts) implements Admission {
}
