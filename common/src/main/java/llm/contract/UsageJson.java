package llm.contract;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import llm.contract.UsageEvent;

import java.util.Set;

/** Shared mapper for the usage-event JSON the ledger stream carries. */
public final class UsageJson {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /**
     * The exact property set a well-formed body carries: no more, no less.
     * The names double as the record's, so the two cannot drift silently —
     * a field added to one without the other fails every deserialization.
     */
    static final Set<String> PROPERTIES = Set.of(
            "keyId", "sessionId", "logicalModel", "providerModel", "provider",
            "inputTokens", "outputTokens", "cacheCreationTokens", "cacheReadTokens",
            "ttftMs", "latencyMs", "status", "routeReason", "ts",
            "teamId", "costMicros", "priceBookVersion", "requestId");

    private UsageJson() {
    }

    public static String serialize(UsageEvent event) {
        if (event == null) {
            // Jackson writes "null" for a null value instead of throwing; the
            // request-path sink wants a self-describing line, never "null".
            return "{\"error\":\"usage serialization failed\"}";
        }
        try {
            return MAPPER.writeValueAsString(event);
        } catch (Exception e) {
            return "{\"error\":\"usage serialization failed\"}";
        }
    }

    /**
     * Parses one event body strictly: it must be a JSON object carrying
     * exactly the known properties. An unknown property means a producer
     * from another version of the contract; a missing one is not a default
     * but an invented value waiting to happen. Both fail, unlike
     * {@link #serialize}, which swallows because it sits on the request
     * path — this side sits on a consumer that drops what it cannot read.
     *
     * @throws IllegalArgumentException for any body that is not one complete event
     */
    public static UsageEvent deserialize(String json) {
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("usage event body is not readable JSON", e);
        }
        if (!root.isObject() || root.size() != PROPERTIES.size() || !hasEveryProperty(root)) {
            throw new IllegalArgumentException(
                    "usage event body must carry exactly the known properties");
        }
        try {
            return MAPPER.treeToValue(root, UsageEvent.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("usage event property values do not fit the contract", e);
        }
    }

    private static boolean hasEveryProperty(JsonNode root) {
        for (String property : PROPERTIES) {
            if (!root.has(property)) {
                return false;
            }
        }
        return true;
    }
}
