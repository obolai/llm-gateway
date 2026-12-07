package llm.log;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Renders one event as a single JSON line: fixed key order, millisecond UTC timestamps. */
public final class LogJson {

    /** UTC, always three fractional digits: …T10:15:30.000Z, never …T10:15:30Z. */
    private static final DateTimeFormatter TIME =
            new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private LogJson() {
    }

    /** Never throws: a line that cannot be rendered is replaced by the fixed fallback line. */
    public static String serialize(LogEvent event) {
        try {
            return MAPPER.writeValueAsString(lineOf(event));
        } catch (Exception e) {
            return fallbackLine(event);
        }
    }

    private static Map<String, Object> lineOf(LogEvent event) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("time", TIME.format(event.time()));
        line.put("level", event.level().name());
        line.put("service", event.service());
        line.put("event", event.event());
        for (Map.Entry<String, Object> field : event.fields().entrySet()) {
            if (field.getValue() != null) {
                line.put(field.getKey(), field.getValue());
            }
        }
        if (event.error() != null) {
            line.put("error", describe(event.error()));
            line.put("stack", stackTrace(event.error()));
        }
        return line;
    }

    /** "<exception class>: <message>", or the bare class when there is no message. */
    private static String describe(Throwable error) {
        return error.getMessage() == null
                ? error.getClass().getName()
                : error.getClass().getName() + ": " + error.getMessage();
    }

    /** The exception's frames, then each cause prefixed "Caused by: "; frames joined with "\n\tat ". */
    private static String stackTrace(Throwable error) {
        StringBuilder trace = new StringBuilder();
        appendThrowable(trace, error);
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(error);
        Throwable cause = error.getCause();
        while (cause != null && seen.add(cause)) {
            appendThrowable(trace.append("\nCaused by: "), cause);
            cause = cause.getCause();
        }
        return trace.toString();
    }

    private static void appendThrowable(StringBuilder trace, Throwable error) {
        trace.append(error);
        for (StackTraceElement frame : error.getStackTrace()) {
            trace.append("\n\tat ").append(frame);
        }
    }

    /**
     * Hand-built so it survives whatever killed rendering: the four fixed
     * identity keys and the fixed fallback event id, string-escaped here
     * instead of by Jackson.
     */
    private static String fallbackLine(LogEvent event) {
        return "{\"time\":\"" + TIME.format(event.time())
                + "\",\"level\":\"" + LogLevel.ERROR.name()
                + "\",\"service\":\"" + jsonEscaped(event.service())
                + "\",\"event\":\"log_line_failed\"}";
    }

    private static String jsonEscaped(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> escaped.append(c < 0x20
                        ? String.format("\\u%04x", (int) c)
                        : String.valueOf(c));
            }
        }
        return escaped.toString();
    }
}
