package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Session-key extraction from metadata.user_id. Clients have shipped
 * two shapes: a JSON object carrying session_id, and a legacy flat string
 * with a sessionid_/session_ marker. Extraction must yield the bare id —
 * never a fragment of JSON punctuation — because the value is the grouping
 * key in the usage ledger. A JSON-shaped value therefore never goes through
 * marker extraction, whose substring shear would cut mid-token. An extracted
 * id containing NUL yields null: the ledger cannot store it, and unknown is
 * the honest record — not a mutated id.
 */
public final class SessionIds {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String JSON_MARKER = "session_id";
    private static final String[] FLAT_MARKERS = {"sessionid_", "session_"};

    private SessionIds() {
    }

    public static String fromUserId(String userId) {
        if (userId == null) {
            return null;
        }
        String trimmed = userId.strip();
        String extracted = trimmed.startsWith("{") ? fromJson(trimmed) : fromFlatMarker(userId);
        // A NUL in the extracted id is a value the ledger's text column cannot
        // store; the id is treated as unknown (null), never truncated or
        // stripped — that would silently change the identity later phases key on.
        return extracted.indexOf('\u0000') >= 0 ? null : extracted;
    }

    private static String fromJson(String userId) {
        try {
            JsonNode sessionId = MAPPER.readTree(userId).path(JSON_MARKER);
            if (sessionId.isTextual()) {
                return sessionId.asText();
            }
        } catch (Exception e) {
            // Unparseable or not an object with a textual session_id: the raw
            // value is the most faithful key left, and it is NOT sheared.
        }
        return userId;
    }

    private static String fromFlatMarker(String userId) {
        for (String marker : FLAT_MARKERS) {
            int idx = userId.indexOf(marker);
            if (idx >= 0) {
                return userId.substring(idx + marker.length());
            }
        }
        return userId;
    }
}
