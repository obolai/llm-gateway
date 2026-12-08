package llm.log;

import java.time.Instant;
import java.util.Map;

/** One log line before rendering: fixed identity keys, ordered fields, an optional attached cause. */
public record LogEvent(Instant time, LogLevel level, String service, String event,
                       Map<String, Object> fields, Throwable error) {
}
