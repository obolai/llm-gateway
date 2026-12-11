package llm.log;

import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Renders one event as a single JSON line: fixed key order, millisecond UTC
 * timestamps, ASCII only, and no text longer than the bounds defined here.
 */
public final class LogJson {

    /** UTC, always three fractional digits: …T10:15:30.000Z, never …T10:15:30Z. */
    private static final DateTimeFormatter TIME =
            new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    /** No field value is written longer than this: text that reaches a line may be a client's. */
    private static final int MAX_FIELD_LENGTH = 1_000;

    /** How much of a raw configuration value a message may quote. */
    private static final int MAX_ECHO_LENGTH = 64;

    /** Every line is ASCII: a collector reading bytes never has to guess a charset. */
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(JsonWriteFeature.ESCAPE_NON_ASCII)
            .build();

    private LogJson() {
    }

    /**
     * Never throws for an event it is given: a line that cannot be rendered is
     * replaced by the fixed fallback line. The event itself must not be null —
     * the fallback line still takes its time and service from it — and a null
     * one is refused with a NullPointerException.
     *
     * @throws NullPointerException if {@code event} is null
     */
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
                line.put(field.getKey(), bounded(field.getValue()));
            }
        }
        if (event.error() != null) {
            line.put("error", cut(describe(event.error())));
            // The stack is a trail to a cause, not free text: it is written whole.
            line.put("stack", stackTrace(event.error()));
        }
        return line;
    }

    /** The value as it may be written: a long string cut, and a map's long strings cut with it. */
    private static Object bounded(Object value) {
        if (value instanceof Verbatim whole) {
            // Its caller owns an explicit bound for this text; the guard
            // against accidental long values does not apply to it.
            return whole.value();
        }
        if (value instanceof String text) {
            return cut(text);
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> bounded = new LinkedHashMap<>();
            map.forEach((key, inner) -> bounded.put(key,
                    inner instanceof String text ? cut(text) : inner));
            return bounded;
        }
        return value;
    }

    /** At most MAX_FIELD_LENGTH characters, an ellipsis marking a cut. */
    private static String cut(String value) {
        return cut(value, MAX_FIELD_LENGTH);
    }

    /**
     * A raw configuration value as a message may quote it: its first 64
     * characters, an ellipsis marking a cut. Enough to recognise a typo; too
     * little to print a credential pasted into the wrong variable.
     */
    public static String echo(String value) {
        return cut(value, MAX_ECHO_LENGTH);
    }

    /** At most maxLength characters, an ellipsis marking a cut — never made between the two halves of one character. */
    private static String cut(String value, int maxLength) {
        if (value.length() <= maxLength) {
            return value;
        }
        int end = Character.isHighSurrogate(value.charAt(maxLength - 1)) ? maxLength - 1 : maxLength;
        return value.substring(0, end) + "…";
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
