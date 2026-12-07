package llm.log;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The leveled JSON-lines logger. Immutable: binding a field or changing the
 * threshold returns a new logger, so no line can ever carry another's context.
 */
public final class Log {

    /** Service names appear verbatim in every line: one vocabulary, no free text. */
    private static final Pattern SERVICE_ID = Pattern.compile("[a-z][a-z0-9-]*");

    /** Event ids are stable identifiers that readers join on, never sentences. */
    private static final Pattern EVENT_ID = Pattern.compile("[a-z][a-z0-9_]*");

    private final String service;
    private final LogLevel threshold;
    private final Consumer<String> sink;
    private final Clock clock;
    private final Map<String, Object> boundFields;

    private Log(String service, LogLevel threshold, Consumer<String> sink, Clock clock,
                Map<String, Object> boundFields) {
        this.service = service;
        // A logger without a threshold is a wiring bug; better at construction
        // than at the first request-time call.
        this.threshold = Objects.requireNonNull(threshold, "threshold");
        this.sink = sink;
        this.clock = clock;
        this.boundFields = boundFields;
    }

    /** The service logger: one println per line, so concurrent writers never interleave. */
    public static Log toStderr(String service, LogLevel threshold) {
        return to(service, threshold, System.err::println, Clock.systemUTC());
    }

    public static Log to(String service, LogLevel threshold, Consumer<String> sink, Clock clock) {
        if (service == null || !SERVICE_ID.matcher(service).matches()) {
            throw new IllegalArgumentException(
                    "service name '" + service + "' must match [a-z][a-z0-9-]*");
        }
        return new Log(service, threshold, sink, clock, Map.of());
    }

    /** Returns a logger whose lines also carry this field; this one is unchanged. */
    public Log with(String key, Object value) {
        Map<String, Object> fields = new LinkedHashMap<>(boundFields);
        fields.put(key, value);
        return new Log(service, threshold, sink, clock, fields);
    }

    /** The same logger at another threshold: one sink, one clock, same bound fields. */
    Log withThreshold(LogLevel threshold) {
        return new Log(service, threshold, sink, clock, boundFields);
    }

    public boolean isDebugEnabled() {
        return threshold.admits(LogLevel.DEBUG);
    }

    public void debug(String event, Object... keyValues) {
        log(LogLevel.DEBUG, event, null, keyValues);
    }

    public void info(String event, Object... keyValues) {
        log(LogLevel.INFO, event, null, keyValues);
    }

    public void warn(String event, Object... keyValues) {
        log(LogLevel.WARN, event, null, keyValues);
    }

    public void error(String event, Object... keyValues) {
        log(LogLevel.ERROR, event, null, keyValues);
    }

    public void error(String event, Throwable error, Object... keyValues) {
        log(LogLevel.ERROR, event, error, keyValues);
    }

    public void log(LogLevel level, String event, Throwable error, Object... keyValues) {
        if (level == null) {
            // No argument of a log call may throw out of the logger: a null
            // level is a malformed call like any other.
            fallback("level must not be null");
            return;
        }
        if (!threshold.admits(level)) {
            return; // below the threshold: not built, not written
        }
        if (event == null || !EVENT_ID.matcher(event).matches()) {
            fallback("event id '" + event + "' must match [a-z][a-z0-9_]*");
            return;
        }
        if (keyValues.length % 2 != 0) {
            fallback("key/value arguments do not pair up");
            return;
        }
        Map<String, Object> fields;
        try {
            fields = mergedFields(keyValues);
        } catch (IllegalArgumentException e) {
            fallback(e.getMessage());
            return;
        }
        try {
            String line = LogJson.serialize(
                    new LogEvent(clock.instant(), level, service, event, fields, error));
            sink.accept(line);
        } catch (RuntimeException e) {
            // The one deliberate swallow in the codebase: logging must never
            // break a request, and a dead sink cannot be reported through itself.
        }
    }

    /** Bound fields first in binding order, then call fields in argument order. */
    private Map<String, Object> mergedFields(Object[] keyValues) {
        Map<String, Object> fields = new LinkedHashMap<>(boundFields);
        for (Map.Entry<String, Object> bound : boundFields.entrySet()) {
            requireAllowed(bound.getKey(), bound.getValue());
        }
        for (int i = 0; i < keyValues.length; i += 2) {
            String key = String.valueOf(keyValues[i]);
            Object value = keyValues[i + 1];
            requireAllowed(key, value);
            if (value != null) {
                fields.put(key, value);
            }
        }
        return fields;
    }

    /** A field value is a scalar, or one level of scalars; anything else cannot be a line. */
    private static void requireAllowed(String key, Object value) {
        if (value == null || value instanceof String || value instanceof Number
                || value instanceof Boolean) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Object inner : map.values()) {
                if (!(inner instanceof String || inner instanceof Number
                        || inner instanceof Boolean)) {
                    throw notAllowed(key);
                }
            }
            return;
        }
        throw notAllowed(key);
    }

    private static IllegalArgumentException notAllowed(String key) {
        return new IllegalArgumentException("value for key '" + key
                + "' must be a String, Number, Boolean, or a one-level Map of those");
    }

    /** Replaces a malformed line: ERROR level, fixed event id, detail naming the rule broken. */
    private void fallback(String detail) {
        try {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("detail", detail);
            sink.accept(LogJson.serialize(new LogEvent(clock.instant(), LogLevel.ERROR, service,
                    "log_line_failed", fields, null)));
        } catch (RuntimeException e) {
            // same swallow as log(): a broken fallback must not break the caller either
        }
    }
}
