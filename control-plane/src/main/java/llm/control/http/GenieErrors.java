package llm.control.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Admin API error shape (AGENTS.md rule 8): {"error","detail","hint"}. */
public final class GenieErrors {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private GenieErrors() {
    }

    public static byte[] error(int status, String error, String detail, String hint) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("error", error);
        root.put("detail", detail);
        root.put("hint", hint);
        try {
            return MAPPER.writeValueAsBytes(root);
        } catch (Exception e) {
            return "{\"error\":\"internal\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
    }
}
