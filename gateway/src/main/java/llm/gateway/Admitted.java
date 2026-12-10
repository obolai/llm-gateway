package llm.gateway;

import llm.contract.KeyPolicy;
import llm.gateway.body.RequestFacts;
import llm.gateway.route.RouteAttempt;

import java.time.Instant;
import java.util.List;

/**
 * A request that may be forwarded, with everything the forward and the meter
 * need: the context as known so far, the key, the fields read from the body,
 * the body itself, the hops to send it to in order, and the instant its
 * budget reservation was stamped — the correction after the response books
 * against the counters that reservation went to.
 */
record Admitted(RequestContext context, KeyPolicy policy, RequestFacts facts, byte[] body,
                List<RouteAttempt> attempts, Instant reservedAt) implements Admission {
}
