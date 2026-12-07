package llm.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import llm.control.db.UncheckedSQLException;
import llm.log.Log;
import llm.log.LogLevel;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The admin request line as a pure function of how a request ended: the level
 * rule over status and reason, the reason table for answers the routes give
 * without a failure, and a value that was never learned left out of the JSON
 * rather than printed as null.
 */
class AdminRequestLineTest {

    private static final Instant TIME = Instant.parse("2026-12-06T10:15:30.123Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<String> lines = new ArrayList<>();
    private final Log log =
            Log.to("admin", LogLevel.DEBUG, lines::add, Clock.fixed(TIME, ZoneOffset.UTC));

    /** One row of the reason table: an answer the route gave without a failure names itself by status. */
    private record ReasonCase(int status, String reason) {
        @Override
        public String toString() {
            return "status " + status;
        }
    }

    /** One row of the level rule: the status and reason a line carries, and the level it must get. */
    private record LevelCase(int status, String reason, LogLevel level) {
        @Override
        public String toString() {
            return "status " + status + ", reason " + reason;
        }
    }

    private JsonNode theLine() throws IOException {
        assertEquals(1, lines.size(), lines::toString);
        return JSON.readTree(lines.get(0));
    }

    @Test
    void theStatusNamesTheReasonWhenNoFailureDid() {
        // The routes answer 4xx without throwing, so the line derives the
        // reason from the status. A 5xx never comes from this table — its
        // reason is whatever failure caused it — and neither does a 2xx carry
        // one, because nothing went wrong.
        List<ReasonCase> cases = List.of(
                new ReasonCase(400, "invalid_request"),
                new ReasonCase(401, "unauthorized"),
                new ReasonCase(404, "not_found"),
                new ReasonCase(409, "conflict"),
                new ReasonCase(200, null),
                new ReasonCase(201, null),
                new ReasonCase(500, null));
        for (ReasonCase c : cases) {
            assertEquals(c.reason(), AdminRequestLine.reasonFor(c.status()), c.toString());
        }
    }

    @Test
    void theStatusSetsTheLevel() {
        // A 5xx means a person should look; a 4xx was handled; a 2xx is a
        // routine fact. Each 4xx row carries the reason its status derives,
        // because no non-2xx leaves without one.
        List<LevelCase> cases = List.of(
                new LevelCase(200, null, LogLevel.INFO),
                new LevelCase(201, null, LogLevel.INFO),
                new LevelCase(400, "invalid_request", LogLevel.WARN),
                new LevelCase(401, "unauthorized", LogLevel.WARN),
                new LevelCase(404, "not_found", LogLevel.WARN),
                new LevelCase(409, "conflict", LogLevel.WARN),
                new LevelCase(500, "db_error", LogLevel.ERROR),
                new LevelCase(500, "internal_error", LogLevel.ERROR));
        for (LevelCase c : cases) {
            assertEquals(c.level(), AdminRequestLine.level(c.status(), c.reason()), c.toString());
        }
    }

    @Test
    void aDatabaseFailureIsAnErrorLineWhoseStackStartsWithItsOwnFrames() throws IOException {
        // The attached failure is the wrapper the repositories throw; its own
        // line leads the stack, and the cause follows behind it, so an
        // operator reads what the control-plane caught before what Postgres
        // reported.
        SQLException cause = new SQLException("connection refused");
        UncheckedSQLException failure = new UncheckedSQLException("database operation failed", cause);

        AdminRequestLine.write(log, "GET", "/teams", 500, "db_error", failure, 42);

        JsonNode line = theLine();
        assertEquals("ERROR", line.path("level").asText());
        assertEquals("db_error", line.path("reason").asText());
        assertEquals("llm.control.db.UncheckedSQLException: database operation failed",
                line.path("error").asText());
        assertTrue(line.path("stack").asText()
                        .startsWith("llm.control.db.UncheckedSQLException: database operation failed"),
                line.path("stack").asText());
        assertTrue(line.path("stack").asText().contains("Caused by: java.sql.SQLException: connection refused"),
                line.path("stack").asText());
    }

    @Test
    void aServedRequestIsOneExactLine() throws IOException {
        // One complete answer, byte for byte: the field order, the names, and
        // nothing else on a request that had no reason and no failure.
        AdminRequestLine.write(log, "POST", "/teams", 201, null, null, 8210);

        assertEquals(1, lines.size(), lines::toString);
        assertEquals("{\"time\":\"2026-12-06T10:15:30.123Z\",\"level\":\"INFO\",\"service\":\"admin\","
                + "\"event\":\"request\",\"method\":\"POST\",\"path\":\"/teams\",\"status\":201,"
                + "\"latencyMs\":8210}", lines.get(0));
    }

    @Test
    void aVanishedClientIsAWarnLineWithoutAStatus() throws IOException {
        // The client left before anything was sent: there is no status to
        // report, and a disconnect was handled, so it is only notable.
        AdminRequestLine.write(log, "POST", "/keys", -1, "client_disconnected", null, 3);

        JsonNode line = theLine();
        assertEquals("WARN", line.path("level").asText());
        assertEquals("client_disconnected", line.path("reason").asText());
        assertFalse(line.has("status"), line.toString());
        assertEquals(3, line.path("latencyMs").asInt());
        assertFalse(lines.get(0).contains("null"), lines.get(0));
    }

    @Test
    void aFailureThatCouldNotBeAnsweredStillReportsA500() throws IOException {
        // Nothing was sent and the client had not vanished — the server tried
        // and failed. The line says 500 even though the code never reached the
        // wire, so the outcome is countable among the errors.
        AdminRequestLine.write(log, "GET", "/teams", -1, "internal_error", null, 5);

        JsonNode line = theLine();
        assertEquals("ERROR", line.path("level").asText());
        assertEquals(500, line.path("status").asInt());
        assertEquals("internal_error", line.path("reason").asText());
    }
}
