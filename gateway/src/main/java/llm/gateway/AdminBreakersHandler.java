package llm.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;
import llm.gateway.errors.AnthropicErrors;
import llm.gateway.route.Breakers;
import llm.gateway.route.CircuitBreaker;
import llm.log.Log;
import llm.log.LogLevel;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * The per-pod breaker view and the operator's manual resume lever:
 * GET /admin/breakers renders every registry-named provider's live state on
 * this replica, and POST /admin/breakers/{provider}/reset clears one
 * provider's streaks, failures, and backoff so the next request is ordinary
 * traffic through a healthy-looking provider. Both answer only to the admin
 * bearer token — an unset token answers 401 always and the gateway serves
 * traffic regardless, and a virtual key never opens them. Every hit leaves
 * one request line: a reset is an operator's mutation, and the line is its
 * audit trail.
 */
final class AdminBreakersHandler implements HttpHandler {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LIST_PATH = "/admin/breakers";
    private static final String RESET_PREFIX = "/admin/breakers/";
    private static final String RESET_SUFFIX = "/reset";
    /** What HttpExchange.getResponseCode() answers when no status line was sent. */
    private static final int NOTHING_SENT = -1;

    private final Breakers breakers;
    private final SortedSet<String> providers;
    private final byte[] expectedBearer;
    private final Log log;

    AdminBreakersHandler(Breakers breakers, ModelRegistry registry, String adminToken, Log log) {
        this.breakers = breakers;
        // The registry names the providers that can be routed; a provider it
        // does not name has no breaker worth reading or resetting.
        SortedSet<String> names = new TreeSet<>();
        for (ModelEntry entry : registry.models().values()) {
            names.add(entry.provider());
        }
        this.providers = names;
        // Null when unconfigured: a blank token must not authenticate anything.
        this.expectedBearer = adminToken == null || adminToken.isBlank()
                ? null
                : ("Bearer " + adminToken).getBytes(StandardCharsets.UTF_8);
        this.log = log;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        long start = System.nanoTime();
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String reason = null;
        Throwable failure = null;
        try {
            reason = serve(exchange, method, path);
        } catch (IOException e) {
            // The client is gone; there is nothing left to write it.
            reason = "client_disconnected";
        } catch (RuntimeException e) {
            reason = "internal_error";
            failure = e;
            respondQuietly(exchange, 500, AnthropicErrors.apiError("admin breaker route failed"));
        }
        writeLine(method, path, exchange.getResponseCode(), reason, failure,
                (System.nanoTime() - start) / 1_000_000);
    }

    /** Auth first — a 401 outranks any routing answer — then the two routes. */
    private String serve(HttpExchange exchange, String method, String path) throws IOException {
        if (!authorized(exchange)) {
            respond(exchange, 401, AnthropicErrors.unauthorized());
            return "unauthorized";
        }
        if ("GET".equals(method) && LIST_PATH.equals(path)) {
            list(exchange);
            return null;
        }
        String provider = resetTarget(method, path);
        if (provider != null) {
            return reset(exchange, provider);
        }
        respond(exchange, 404, AnthropicErrors.badRequest("no such admin route: " + method + " " + path));
        return "not_found";
    }

    /** One constant-time comparison over the whole header — no early exit on mismatch. */
    private boolean authorized(HttpExchange exchange) {
        if (expectedBearer == null) {
            return false;
        }
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return header != null
                && MessageDigest.isEqual(header.getBytes(StandardCharsets.UTF_8), expectedBearer);
    }

    /** The provider a reset path names, or null when the path is not one. */
    private static String resetTarget(String method, String path) {
        if (!"POST".equals(method) || !path.startsWith(RESET_PREFIX) || !path.endsWith(RESET_SUFFIX)) {
            return null;
        }
        int begin = RESET_PREFIX.length();
        int end = path.length() - RESET_SUFFIX.length();
        if (begin >= end) {
            return null; // "/admin/breakers/reset": no provider is named
        }
        String provider = path.substring(begin, end);
        return provider.contains("/") ? null : provider;
    }

    private void list(HttpExchange exchange) throws IOException {
        ArrayNode rows = MAPPER.createArrayNode();
        for (String provider : providers) {
            rows.add(row(provider, breakers.forProvider(provider).snapshot()));
        }
        respond(exchange, 200, MAPPER.writeValueAsBytes(rows));
    }

    private String reset(HttpExchange exchange, String provider) throws IOException {
        if (!providers.contains(provider)) {
            respond(exchange, 404, AnthropicErrors.badRequest("no breaker for provider " + provider
                    + ": the registry names no such provider"));
            return "not_found";
        }
        breakers.forProvider(provider).reset();
        respond(exchange, 200, MAPPER.writeValueAsBytes(
                row(provider, breakers.forProvider(provider).snapshot())));
        return null;
    }

    private static ObjectNode row(String provider, CircuitBreaker.Snapshot snapshot) {
        ObjectNode row = MAPPER.createObjectNode();
        row.put("provider", provider);
        row.put("state", snapshot.state());
        row.put("streak", snapshot.streak());
        if (snapshot.backoffUntil() == null) {
            row.putNull("backoffUntil");
        } else {
            row.put("backoffUntil", snapshot.backoffUntil().toString());
        }
        return row;
    }

    /**
     * The one line every admin hit leaves: ERROR when a person should look,
     * WARN when it was refused, INFO when it answered. Same shape as the
     * request line the /v1 routes write, minus the request-scoped fields an
     * admin hit never has.
     */
    private void writeLine(String method, String path, int responseCode, String reason,
                           Throwable failure, long latencyMs) {
        Integer status = responseCode == NOTHING_SENT
                ? ("client_disconnected".equals(reason) ? null : 500)
                : responseCode;
        String resolved = reason != null ? reason : reasonFor(status);
        LogLevel level = status != null && status >= 500 || "internal_error".equals(resolved)
                ? LogLevel.ERROR
                : resolved == null ? LogLevel.INFO : LogLevel.WARN;
        log.log(level, "request", failure, "method", method, "path", path, "status", status,
                "reason", resolved, "latencyMs", latencyMs);
    }

    private static String reasonFor(Integer status) {
        if (status == null) {
            return null;
        }
        return switch (status) {
            case 400 -> "invalid_request";
            case 401 -> "unauthorized";
            case 404 -> "not_found";
            default -> null;
        };
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static void respondQuietly(HttpExchange exchange, int status, byte[] body) {
        try {
            respond(exchange, status, body);
        } catch (IOException e) {
            // The client is already gone; the line below still records the hit.
        }
    }
}
