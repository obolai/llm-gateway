package llm.gateway;

import com.sun.net.httpserver.HttpExchange;
import llm.gateway.route.RouteAttempt;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;

/**
 * How one request ended — the only input, with method and path, to its line.
 * A component that was never learned is null, and a null value is left off the
 * line rather than printed as null.
 */
record RequestOutcome(RequestContext context, Integer status, String reason, String detail, Throwable error,
                      String provider, String providerModel, String routeReason, int attempts,
                      Long ttftMs, Long responseBytes) {

    /** Answers the client, then reports the rejection. */
    static RequestOutcome rejected(HttpExchange exchange, int status, byte[] body, String reason,
                                   RequestContext context) throws IOException {
        return rejected(exchange, status, body, reason, context, (Throwable) null);
    }

    /**
     * Answers the client, then reports the rejection. A failure that caused it
     * reaches the line as its message alone: a route refusal is an expected
     * answer and names its provider without a stack trace.
     */
    static RequestOutcome rejected(HttpExchange exchange, int status, byte[] body, String reason,
                                   RequestContext context, Throwable error) throws IOException {
        respond(exchange, status, body);
        return new RequestOutcome(context, status, reason, error == null ? null : error.getMessage(),
                null, null, null, null, 0, null, (long) body.length);
    }

    /**
     * Answers the client, then reports the rejection with the failure that
     * caused it attached: its class and message as {@code error} and its trace
     * as {@code stack}. For a refusal that is the gateway's own doing — a
     * person should look — where the failure's message alone is not enough.
     */
    static RequestOutcome rejectedWithStack(HttpExchange exchange, int status, byte[] body, String reason,
                                            RequestContext context, Throwable error) throws IOException {
        respond(exchange, status, body);
        return new RequestOutcome(context, status, reason, null, error,
                null, null, null, 0, null, (long) body.length);
    }

    /**
     * Answers the client with extra response headers on the answer, then
     * reports the rejection. A refusal that knows when the client may come
     * back — a rate limit — states it in the header clients are taught to
     * read, not only in the body.
     */
    static RequestOutcome rejected(HttpExchange exchange, int status, byte[] body, String reason,
                                   RequestContext context, Map<String, String> headers) throws IOException {
        headers.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
        return rejected(exchange, status, body, reason, context);
    }

    /**
     * The outcome of a request that reached a provider hop. A time to first
     * byte that was never measured stays absent rather than reporting -1.
     */
    static RequestOutcome served(RequestContext context, RouteAttempt served, int attempts,
                                 Integer status, String reason, String detail,
                                 long ttftMs, long responseBytes) {
        return new RequestOutcome(context, status, reason, detail, null,
                served.provider(), served.modelId(), served.routeReason(), attempts,
                ttftMs < 0 ? null : ttftMs, responseBytes);
    }

    /**
     * The client left before an answer could be written. The status is the one
     * already sent, when one was; nothing else about the request was measured.
     */
    static RequestOutcome disconnected(HttpExchange exchange, RequestContext context, IOException e) {
        int sent = exchange.getResponseCode();
        return new RequestOutcome(context, sent > 0 ? sent : null, "client_disconnected", e.toString(),
                null, null, null, null, 0, null, null);
    }

    /**
     * An exception escaped the request path. Reported with its stack, under
     * the status line already sent or a 500 when none was.
     */
    static RequestOutcome crashed(HttpExchange exchange, RequestContext context, RuntimeException e) {
        int sent = exchange.getResponseCode();
        return new RequestOutcome(context, sent > 0 ? sent : 500, "internal_error", null, e,
                null, null, null, 0, null, null);
    }

    /** Writes one Anthropic-shaped JSON answer: status line, content type, body. */
    static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }
}
