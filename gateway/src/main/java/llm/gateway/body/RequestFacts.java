package llm.gateway.body;

/** The only three fields the gateway reads from a request body (spec request path step 3). */
public record RequestFacts(String model, String userId, boolean stream) {
}
