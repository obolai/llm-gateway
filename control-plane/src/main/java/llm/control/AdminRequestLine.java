package llm.control;

import llm.log.Log;
import llm.log.LogLevel;

/**
 * The admin request line. Pure: an outcome in, a level and a field list out.
 * Bodies, query strings, and headers never reach it — the line names the
 * request only by method and path, plus how it ended.
 */
final class AdminRequestLine {

    /** What HttpExchange.getResponseCode() answers when no status line was sent. */
    private static final int NOTHING_SENT = -1;

    /** An error although the client saw nothing: the database could not be asked. */
    private static final String DB_ERROR = "db_error";
    /** An error whatever status line went out: an exception escaped the route. */
    private static final String INTERNAL_ERROR = "internal_error";
    /** The client left before the answer could be written, so nothing was sent. */
    private static final String CLIENT_DISCONNECTED = "client_disconnected";

    private AdminRequestLine() {
    }

    /**
     * ERROR when a person should look — a 5xx, a database that could not be
     * asked, or an exception that escaped a route, even when a 2xx status line
     * had already gone out. WARN when the request was refused or cut short but
     * handled. INFO otherwise.
     */
    static LogLevel level(Integer status, String reason) {
        if (status != null && status >= 500) {
            return LogLevel.ERROR;
        }
        if (DB_ERROR.equals(reason) || INTERNAL_ERROR.equals(reason)) {
            return LogLevel.ERROR;
        }
        return reason == null ? LogLevel.INFO : LogLevel.WARN;
    }

    /** The reason an answer carries when no failure named one: each 4xx the routes give, none for a 2xx. */
    static String reasonFor(Integer status) {
        if (status == null) {
            return null;
        }
        return switch (status) {
            case 400 -> "invalid_request";
            case 401 -> "unauthorized";
            case 404 -> "not_found";
            case 409 -> "conflict";
            default -> null;
        };
    }

    /** Writes the one line a request leaves when it ends. */
    static void write(Log log, String method, String path, int responseCode, String reason,
                      Throwable failure, long latencyMs) {
        Integer status = resolveStatus(responseCode, reason);
        String resolved = reason != null ? reason : reasonFor(status);
        log.log(level(status, resolved), "request", failure,
                "method", method, "path", path, "status", status, "reason", resolved,
                "latencyMs", latencyMs);
    }

    /**
     * The code that was sent; when none was, a vanished client has no status to
     * report while any other unsent outcome still counts as the 500 it was
     * trying to be.
     */
    private static Integer resolveStatus(int responseCode, String reason) {
        if (responseCode != NOTHING_SENT) {
            return responseCode;
        }
        return CLIENT_DISCONNECTED.equals(reason) ? null : 500;
    }
}
