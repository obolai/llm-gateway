package llm.gateway.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import llm.log.Log;
import llm.log.LogLevel;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Captures the gateway's log lines for assertions: one instance holds a
 * sink-backed logger and every line written through it. Server tests poll
 * with {@link #await(String)} because their lines are written from request
 * threads, and can wait for the thread that wrote a line to end before
 * counting lines.
 */
public final class LogCapture {

    private static final long POLL_MS = 50;
    private static final long WAIT_MS = 5_000;

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private volatile Thread lastWriter;
    private final Log log = Log.to("gateway", LogLevel.DEBUG, this::record, Clock.systemUTC());

    /** Records a line together with the thread that wrote it — for a request, its handler thread. */
    private void record(String line) {
        lastWriter = Thread.currentThread();
        lines.add(line);
    }

    /** A logger that discards everything: suites that only need to satisfy a constructor. */
    public static Log silent() {
        return Log.to("gateway", LogLevel.ERROR, line -> { }, Clock.systemUTC());
    }

    /** The capture's logger: DEBUG threshold, so every level is recorded. */
    public Log log() {
        return log;
    }

    /** Waits up to 5s for the only line with this event id; fails when there is none or several. */
    public JsonNode await(String event) {
        awaitCount(event, 1);
        List<JsonNode> matching = withEvent(event);
        assertEquals(1, matching.size(),
                () -> "expected exactly one '" + event + "' line, got " + raw());
        return matching.get(0);
    }

    /** Waits up to 5s until count lines with this event id exist, then returns them. */
    public List<JsonNode> awaitCount(String event, int count) {
        long deadline = System.nanoTime() + WAIT_MS * 1_000_000;
        while (withEvent(event).size() < count && System.nanoTime() < deadline) {
            sleep();
        }
        List<JsonNode> matching = withEvent(event);
        assertTrue(matching.size() >= count,
                () -> "expected " + count + " '" + event + "' lines within " + WAIT_MS + "ms, got " + raw());
        return matching;
    }

    /** Every captured line, parsed. */
    public List<JsonNode> all() {
        List<JsonNode> parsed = new ArrayList<>();
        for (String line : lines) {
            parsed.add(parse(line));
        }
        return parsed;
    }

    /** The raw lines as written, in order. */
    public List<String> raw() {
        return List.copyOf(lines);
    }

    /** The thread that wrote the latest line; null until one has been written. */
    public Thread lastWriter() {
        return lastWriter;
    }

    /** Forgets every captured line, so a later request can be asserted on its own. */
    public void clear() {
        lines.clear();
        lastWriter = null;
    }

    private List<JsonNode> withEvent(String event) {
        List<JsonNode> matching = new ArrayList<>();
        for (JsonNode node : all()) {
            if (event.equals(node.path("event").asText())) {
                matching.add(node);
            }
        }
        return matching;
    }

    private JsonNode parse(String line) {
        try {
            return mapper.readTree(line);
        } catch (IOException e) {
            throw new IllegalStateException("not a JSON log line: " + line, e);
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while awaiting a log line", e);
        }
    }
}
