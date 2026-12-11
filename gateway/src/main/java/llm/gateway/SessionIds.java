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
 * id containing NUL or an unpaired UTF-16 surrogate yields null: the ledger's
 * text column refuses NUL, and the publish wire's UTF-8 REPLACE would turn a
 * lone surrogate into '?' — unknown is the honest record, not a mutated id.
 * A paired surrogate (a real supplementary character) passes through
 * untouched.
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
        return ledgerCanStore(extracted) ? extracted : null;
    }

    /**
     * Whether the ledger keeps this id verbatim. NUL is refused by the text
     * column; an unpaired surrogate — a high with no low after it, or a low
     * with no high before it — would be silently mangled to '?' by the UTF-8
     * REPLACE the Redis wire encode performs. Either way the id is unknown
     * (null), never truncated or stripped — that would silently change the
     * identity later phases key on.
     */
    private static boolean ledgerCanStore(String id) {
        int i = 0;
        while (i < id.length()) {
            char c = id.charAt(i);
            if (c == '\u0000' || Character.isLowSurrogate(c)) {
                return false;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= id.length() || !Character.isLowSurrogate(id.charAt(i + 1))) {
                    return false;
                }
                i++; // the pair is one code point
            }
            i++;
        }
        return true;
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
