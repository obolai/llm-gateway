package llm.gateway;

import llm.contract.KeyPolicy;

/**
 * A request taken in: the context as known so far, the key it authenticated
 * with, and its body as the bytes that arrived — the same bytes the forward
 * sends, unless a hop re-addresses the model.
 */
record Received(RequestContext context, KeyPolicy policy, byte[] body) implements Intake {
}
