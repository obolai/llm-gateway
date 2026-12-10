package llm.gateway.errors;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.UncheckedIOException;

/**
 * Client-facing error bodies in the Anthropic error shape, so Claude Code's
 * SDK renders them natively (spec: Error handling).
 */
public final class AnthropicErrors {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AnthropicErrors() {
    }

    public static byte[] error(String type, String message) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "error");
        ObjectNode err = root.putObject("error");
        err.put("type", type);
        err.put("message", message);
        try {
            return MAPPER.writeValueAsBytes(root);
        } catch (java.io.IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] unauthorized() {
        return error("authentication_error", "invalid or missing API key");
    }

    public static byte[] requestTooLarge() {
        return error("request_too_large", "request body exceeds the 32MB limit");
    }

    public static byte[] badRequest(String message) {
        return error("invalid_request_error", message);
    }

    public static byte[] apiError(String message) {
        return error("api_error", message);
    }

    public static byte[] permissionDenied(String message) {
        return error("permission_error", message);
    }

    public static byte[] rateLimited(String message) {
        return error("rate_limit_error", message);
    }

    public static byte[] overloaded(String message) {
        return error("overloaded_error", message);
    }

    public static byte[] methodNotAllowed() {
        return error("invalid_request_error", "method not allowed");
    }
}
