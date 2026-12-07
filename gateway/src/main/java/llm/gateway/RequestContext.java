package llm.gateway;

import llm.contract.KeyPolicy;

import java.util.UUID;

/**
 * What the handler learned about one request, in the order it learned it.
 * Immutable: every fact returns a new context and leaves this one alone, so
 * a line can only carry what the request had actually reached.
 */
record RequestContext(String requestId, String keyId, String model, Boolean stream, Integer requestBytes) {

    /** A request on arrival: its gateway-issued id, and nothing else known yet. */
    static RequestContext start() {
        return new RequestContext("req_" + UUID.randomUUID().toString().replace("-", ""),
                null, null, null, null);
    }

    /** The key the request authenticated with. */
    RequestContext identified(KeyPolicy policy) {
        return new RequestContext(requestId, String.valueOf(policy.keyId()), model, stream, requestBytes);
    }

    /** How many body bytes arrived, once the body has been read in full. */
    RequestContext withBytes(int bodyBytes) {
        return new RequestContext(requestId, keyId, model, stream, bodyBytes);
    }

    /** The model the client asked for, and whether it asked for a stream. */
    RequestContext withModel(String model, boolean stream) {
        return new RequestContext(requestId, keyId, model, stream, requestBytes);
    }
}
