package llm.gateway.proxy;

import com.sun.net.httpserver.Headers;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Envelope-only header handling (spec D7): strip auth and hop-by-hop headers,
 * keep content-type and anthropic-* verbatim. The provider key is added by the
 * caller, never copied from the client.
 */
public final class ForwardHeaders {

    private static final Set<String> STRIPPED = Set.of(
            "host", "authorization", "x-api-key", "content-length", "connection",
            "transfer-encoding", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "upgrade", "expect");

    private ForwardHeaders() {
    }

    public static Map<String, String> build(Headers requestHeaders) {
        Map<String, String> forward = new HashMap<>();
        requestHeaders.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            boolean keep = !STRIPPED.contains(lower)
                    && (lower.equals("content-type") || lower.startsWith("anthropic-"));
            if (keep && !values.isEmpty()) {
                forward.put(lower, values.get(0));
            }
        });
        return forward;
    }
}
