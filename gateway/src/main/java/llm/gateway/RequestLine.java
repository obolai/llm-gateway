package llm.gateway;

import llm.log.Log;
import llm.log.LogLevel;

/**
 * The line itself. Pure: an outcome in, a level and a field list out. The
 * request id is not among the fields — it is bound to the request-scoped
 * logger every line about the request goes through.
 */
final class RequestLine {

    /** An error although the client saw a 4xx: the key database could not be asked. */
    private static final String POLICY_LOOKUP_FAILED = "policy_lookup_failed";
    /** An error whatever status line went out: an exception escaped the request path. */
    private static final String INTERNAL_ERROR = "internal_error";

    private RequestLine() {
    }

    /** Milliseconds since a nanoTime reading: the line's own measure of a request. */
    static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /**
     * ERROR when a person should look — a 5xx, a key database that could not be
     * asked (the client's key may be fine), or an exception that escaped the
     * request path, even after a 2xx status line had gone out. WARN when the
     * request was refused or cut short but handled. INFO otherwise.
     */
    static LogLevel level(Integer status, String reason) {
        if (status != null && status >= 500) {
            return LogLevel.ERROR;
        }
        if (POLICY_LOOKUP_FAILED.equals(reason) || INTERNAL_ERROR.equals(reason)) {
            return LogLevel.ERROR;
        }
        return reason == null ? LogLevel.INFO : LogLevel.WARN;
    }

    /** Writes the one line a request leaves when it ends. */
    static void write(Log requestLog, String method, String path, RequestOutcome outcome, long latencyMs) {
        requestLog.log(level(outcome.status(), outcome.reason()), "request", outcome.error(),
                "method", method, "path", path, "status", outcome.status(), "reason", outcome.reason(),
                "detail", outcome.detail(), "attempts", outcome.attempts(), "ttftMs", outcome.ttftMs(),
                "latencyMs", latencyMs, "stream", outcome.context().stream(),
                "requestBytes", outcome.context().requestBytes(), "responseBytes", outcome.responseBytes(),
                "keyId", outcome.context().keyId(), "model", outcome.context().model(),
                "provider", outcome.provider(), "providerModel", outcome.providerModel(),
                "routeReason", outcome.routeReason());
    }
}
