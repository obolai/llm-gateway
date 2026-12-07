package llm.gateway;

import llm.log.Log;
import llm.log.LogLevel;

/**
 * The line itself. Pure: an outcome in, a level and a field list out. The
 * request id is not among the fields — it is bound to the request-scoped
 * logger every line about the request goes through.
 */
final class RequestLine {

    /** The one reason that is an error although its status is a 4xx. */
    private static final String POLICY_LOOKUP_FAILED = "policy_lookup_failed";

    private RequestLine() {
    }

    /**
     * ERROR when a person should look — a 5xx, or a key database that could not
     * be asked (the client's key may be fine). WARN when the request was
     * refused or cut short but handled. INFO otherwise.
     */
    static LogLevel level(Integer status, String reason) {
        if (status != null && status >= 500) {
            return LogLevel.ERROR;
        }
        if (POLICY_LOOKUP_FAILED.equals(reason)) {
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
