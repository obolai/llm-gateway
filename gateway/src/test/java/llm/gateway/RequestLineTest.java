package llm.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import llm.gateway.errors.AnthropicErrors;
import llm.gateway.testsupport.StubExchange;
import llm.log.Log;
import llm.log.LogLevel;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The request line as a pure function of how a request ended: the level rule
 * over status and reason, and a value that was never learned left out of the
 * JSON rather than printed as null.
 */
class RequestLineTest {

    private static final Instant TIME = Instant.parse("2026-12-06T10:15:30.123Z");
    private static final String REQUEST_ID = "req_0123456789abcdef0123456789abcdef";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<String> lines = new ArrayList<>();
    private final Log requestLog =
            Log.to("gateway", LogLevel.DEBUG, lines::add, Clock.fixed(TIME, ZoneOffset.UTC))
                    .with("requestId", REQUEST_ID);

    /** One row of the level rule: the status and reason a line carries, and the level it must get. */
    private record LevelCase(Integer status, String reason, LogLevel level) {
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
    void theStatusSetsTheLevel() {
        // A 5xx means a person should look; every other status is routine unless
        // a reason says otherwise. Each non-2xx row carries the reason the
        // handler sends it with, because no non-2xx leaves without one.
        List<LevelCase> cases = List.of(
                new LevelCase(200, null, LogLevel.INFO),
                new LevelCase(201, null, LogLevel.INFO),
                new LevelCase(400, "unreadable_body", LogLevel.WARN),
                new LevelCase(400, "invalid_header", LogLevel.WARN),
                new LevelCase(401, "unknown_key", LogLevel.WARN),
                new LevelCase(403, "model_not_allowed", LogLevel.WARN),
                new LevelCase(404, "unknown_model", LogLevel.WARN),
                new LevelCase(413, "body_too_large", LogLevel.WARN),
                new LevelCase(429, "upstream_status", LogLevel.WARN),
                new LevelCase(500, "upstream_status", LogLevel.ERROR),
                new LevelCase(502, "provider_unreachable", LogLevel.ERROR),
                new LevelCase(529, "upstream_status", LogLevel.ERROR));
        for (LevelCase c : cases) {
            assertEquals(c.level(), RequestLine.level(c.status(), c.reason()), c.toString());
        }
    }

    @Test
    void theReasonSetsTheLevelWhenTheStatusDoesNot() {
        // A vanished client or a cut stream was handled, so it is only notable.
        // A key database that could not be asked is the gateway's own fault: an
        // error, although the client merely sees a 401. So is an exception that
        // escaped the request path, even when a 2xx status line had already
        // gone out and the client never saw the crash.
        assertEquals(LogLevel.WARN, RequestLine.level(null, "client_disconnected"));
        assertEquals(LogLevel.WARN, RequestLine.level(200, "stream_aborted"));
        assertEquals(LogLevel.ERROR, RequestLine.level(401, "policy_lookup_failed"));
        assertEquals(LogLevel.ERROR, RequestLine.level(200, "internal_error"));
        assertEquals(LogLevel.INFO, RequestLine.level(null, null));
    }

    @Test
    void aRejectionAnswersTheClientAndReportsItsOwnErrorBody() throws IOException {
        // Nothing was forwarded, so the line counts no attempt and no first-byte
        // time; the only bytes the client received are the error body, and its
        // length is what the line reports. The key was never identified.
        byte[] body = AnthropicErrors.unauthorized();
        StubExchange exchange = StubExchange.post("sk-llm-any", "{}", null);
        RequestOutcome outcome = RequestOutcome.rejected(
                exchange, 401, body, "unknown_key", RequestContext.start());

        RequestLine.write(requestLog, "POST", "/v1/messages", outcome, 7);

        assertEquals(401, exchange.getResponseCode(), "a rejection is answered before it is reported");
        JsonNode line = theLine();
        assertEquals("WARN", line.path("level").asText());
        assertEquals(401, line.path("status").asInt());
        assertEquals("unknown_key", line.path("reason").asText());
        assertEquals(0, line.path("attempts").asInt());
        assertEquals(body.length, line.path("responseBytes").asInt());
        assertFalse(line.has("ttftMs"), line.toString());
        assertFalse(line.has("keyId"), line.toString());
        assertFalse(line.has("provider"), line.toString());
    }

    @Test
    void aValueThatWasNeverLearnedIsLeftOutNeverNull() throws IOException {
        // A client that left before anything was sent has no status, no
        // first-byte time and no identified key. Each is omitted: a JSON null
        // would read as a measurement, not as "unknown".
        RequestOutcome outcome = new RequestOutcome(RequestContext.start(), null, "client_disconnected",
                "java.io.IOException: client vanished", null, null, null, null, 0, null, null);

        RequestLine.write(requestLog, "POST", "/v1/messages", outcome, 3);

        JsonNode line = theLine();
        assertEquals("WARN", line.path("level").asText());
        assertEquals("client_disconnected", line.path("reason").asText());
        assertEquals("java.io.IOException: client vanished", line.path("detail").asText());
        assertEquals(0, line.path("attempts").asInt());
        assertEquals(3, line.path("latencyMs").asInt());
        assertEquals(REQUEST_ID, line.path("requestId").asText());
        for (String absent : List.of("status", "ttftMs", "keyId", "model", "provider", "routeReason",
                "stream", "requestBytes", "responseBytes")) {
            assertFalse(line.has(absent), "'" + absent + "' must be absent: " + line);
        }
        assertFalse(lines.get(0).contains("null"), lines.get(0));
    }

    @Test
    void everyRequestGetsAFreshWellFormedId() {
        // The id joins a request's line to its usage event: a repeat would join
        // two requests, and anything but 32 lowercase hex characters breaks the
        // grep that does the joining.
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String id = RequestContext.start().requestId();
            assertTrue(id.matches("req_[0-9a-f]{32}"), id);
            assertTrue(seen.add(id), "issued twice: " + id);
        }
    }

    @Test
    void aServedRequestIsOneExactLine() throws IOException {
        // One complete outcome, byte for byte: the field order, the names, and
        // nothing else on a request that had no reason, detail, or error.
        RequestContext context = new RequestContext(REQUEST_ID, "9", "glm-5.3", false, 512);
        RequestOutcome outcome = new RequestOutcome(context, 200, null, null, null,
                "glm", "glm-5.3", "home", 1, 412L, 64L);

        RequestLine.write(requestLog, "POST", "/v1/messages", outcome, 8210);

        assertEquals(1, lines.size(), lines::toString);
        assertEquals("{\"time\":\"2026-12-06T10:15:30.123Z\",\"level\":\"INFO\",\"service\":\"gateway\","
                + "\"event\":\"request\",\"requestId\":\"req_0123456789abcdef0123456789abcdef\","
                + "\"method\":\"POST\",\"path\":\"/v1/messages\",\"status\":200,\"attempts\":1,"
                + "\"ttftMs\":412,\"latencyMs\":8210,\"stream\":false,\"requestBytes\":512,"
                + "\"responseBytes\":64,\"keyId\":\"9\",\"model\":\"glm-5.3\",\"provider\":\"glm\","
                + "\"providerModel\":\"glm-5.3\",\"routeReason\":\"home\"}", lines.get(0));
    }
}
