package llm.gateway.route;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds a quota-reset instant in a 429 body's text prefix. Only explicitly
 * delimited renderings count as times — an undelimited digit run is usually
 * a trace id whose leading digits happen to be date-shaped, and reading a
 * reset out of it would park a seconds-scale rate limit behind a multi-hour
 * backoff. No defaulting here: a body with no readable reset leaves the
 * backoff length to the caller.
 */
public final class ResetTime {

    /**
     * Zone-less boundaries are the provider's documented reset boundary,
     * which is Beijing time. Beijing has no daylight saving, so the +08:00
     * reading is stable year-round.
     */
    private static final ZoneId ZONE_LESS_DEFAULT = ZoneId.of("Asia/Shanghai");

    /** ISO-8601 offset date-time, or the flush style (minutes, optional
     * compact offset — absent offset reads as Beijing time). */
    private static final Pattern RESET = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2})T(\\d{2}:\\d{2}:\\d{2})(Z|[+-]\\d{2}:\\d{2})"
                    + "|(\\d{4}-\\d{2}-\\d{2}) (\\d{2}:\\d{2})(?: ?([+-]\\d{4}))?");

    private ResetTime() {
    }

    /** The first parseable reset timestamp in the prefix, if any. */
    public static Optional<Instant> in(String bodyPrefix) {
        if (bodyPrefix == null || bodyPrefix.isEmpty()) {
            return Optional.empty();
        }
        Matcher matcher = RESET.matcher(bodyPrefix);
        int from = 0;
        while (matcher.find(from)) {
            Instant parsed = parse(matcher);
            if (parsed != null) {
                return Optional.of(parsed);
            }
            from = matcher.start() + 1;
        }
        return Optional.empty();
    }

    private static Instant parse(Matcher matcher) {
        try {
            if (matcher.group(1) != null) {
                LocalDateTime local = LocalDateTime.parse(matcher.group(1) + "T" + matcher.group(2));
                return local.atOffset(ZoneOffset.of(matcher.group(3))).toInstant();
            }
            LocalDateTime local = LocalDateTime.parse(matcher.group(4) + "T" + matcher.group(5));
            if (matcher.group(6) != null) {
                return local.atOffset(ZoneOffset.of(matcher.group(6))).toInstant();
            }
            return local.atZone(ZONE_LESS_DEFAULT).toInstant();
        } catch (DateTimeException e) {
            return null;
        }
    }
}
