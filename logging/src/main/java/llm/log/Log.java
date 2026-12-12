package llm.log;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

    /** Field keys are camelCase: readers select a line's values by name. */
    private static final Pattern FIELD_KEY = Pattern.compile("[a-z][A-Za-z0-9]*");

    /** The four keys every line begins with; a field may never take one of their names. */
    private static final Set<String> FIXED_KEYS = Set.of("time", "level", "service", "event");

    private final String service;
    private final LogLevel threshold;
    private final Consumer<String> sink;
    private final Clock clock;
    private final Map<String, Object> boundFields;

    private Log(String service, LogLevel threshold, Consumer<String> sink, Clock clock,
                Map<String, Object> boundFields) {
        this.service = service;
        // A logger without a threshold, a sink or a clock is a wiring bug;
        // better at construction than at the first request-time call.
        this.threshold = Objects.requireNonNull(threshold, "threshold");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.clock = Objects.requireNonNull(clock, "clock");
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

    /**
     * Writes one line — or, for a malformed call, the fixed fallback line in
     * its place. Nothing a caller passes can throw out of here: logging must
     * never break a request.
     */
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
        Map<String, Object> fields;
        try {
            fields = fieldsOf(event, keyValues);
        } catch (MalformedCall e) {
            fallback(e.getMessage());
            return;
        } catch (RuntimeException e) {
            // Whatever a bad argument dragged in — a map rewritten while it
            // is read, a key whose toString() throws. Only the class is
            // reported: an unexpected message may quote anything, and a
            // line may not.
            fallback("log call raised " + e.getClass().getName());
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

    /**
     * The fields of the line — bound fields first in binding order, then the
     * call's in argument order — after every argument has been checked.
     */
    private Map<String, Object> fieldsOf(String event, Object[] keyValues) {
        if (event == null || !EVENT_ID.matcher(event).matches()) {
            throw new MalformedCall("event id '" + event + "' must match [a-z][a-z0-9_]*");
        }
        if (keyValues == null) {
            throw new MalformedCall("key/value arguments must not be null");
        }
        if (keyValues.length % 2 != 0) {
            throw new MalformedCall("key/value arguments do not pair up");
        }
        Map<String, Object> fields = new LinkedHashMap<>(boundFields);
        for (Map.Entry<String, Object> bound : boundFields.entrySet()) {
            requireKey(bound.getKey());
            requireAllowed(bound.getKey(), bound.getValue());
        }
        for (int i = 0; i < keyValues.length; i += 2) {
            String key = requireKey(keyValues[i]);
            Object value = keyValues[i + 1];
            requireAllowed(key, value);
            if (value != null) {
                fields.put(key, value);
            }
        }
        return fields;
    }

    /** A field's name: camelCase, and never one of the keys every line begins with. */
    private static String requireKey(Object key) {
        if (key == null) {
            throw new MalformedCall("key must not be null");
        }
        String name = String.valueOf(key);
        if (FIXED_KEYS.contains(name)) {
            throw new MalformedCall("key '" + name + "' is one of the fixed keys of every line");
        }
        if (!FIELD_KEY.matcher(name).matches()) {
            throw new MalformedCall("key '" + name + "' must match [a-z][A-Za-z0-9]*");
        }
        return name;
    }

    /** A field value is a scalar, or one level of scalars; anything else cannot be a line. */
    private static void requireAllowed(String key, Object value) {
        if (value == null || value instanceof String || value instanceof Verbatim
                || value instanceof Number || value instanceof Boolean) {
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

    private static MalformedCall notAllowed(String key) {
        return new MalformedCall("value for key '" + key
                + "' must be a String, Number, Boolean, or a one-level Map of those");
    }

    /** A call that broke one of the logger's own rules: its message names the rule and nothing else. */
    private static final class MalformedCall extends RuntimeException {
        MalformedCall(String message) {
            super(message);
        }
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
