package llm.gateway.route;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reset instant is the difference between a bounded backoff and a wild
 * one: when the body names the boundary, the backoff ends exactly there.
 * All accepted renderings of the same boundary must agree, and a body with
 * no boundary yields nothing — defaulting is the breaker's decision, not
 * the parser's.
 */
class ResetTimeTest {

    /** Midnight Beijing time on 2026-12-12, however it is spelled. */
    private static final Instant BEIJING_MIDNIGHT = Instant.parse("2026-12-11T16:00:00Z");

    private static String quotaBody(String message) {
        return "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"code\":\"1113\","
                + "\"message\":\"" + message + "\"},\"request_id\":\"20261211220007e3a81afbbf814c99\"}";
    }

    @Test
    void extractsIsoOffsetReset() {
        String body = quotaBody("Insufficient balance. Resets at 2026-12-12T00:00:00+08:00.");
        assertEquals(BEIJING_MIDNIGHT, ResetTime.in(body).orElseThrow());
    }

    @Test
    void extractsFlushStyleReset() {
        String body = quotaBody("Plan quota exhausted, resets 2026-12-12 00:00 +0800.");
        assertEquals(BEIJING_MIDNIGHT, ResetTime.in(body).orElseThrow());
    }

    @Test
    void readsZoneLessResetAsShanghai() {
        // A zone-less boundary is the provider's documented reset boundary,
        // which is Beijing time; reading it as any other zone would shift
        // the backoff by hours. Beijing has no daylight saving, so the +08:00
        // reading is stable year-round.
        String body = quotaBody("Plan quota exhausted, resets 2026-12-12 00:00.");
        assertEquals(BEIJING_MIDNIGHT, ResetTime.in(body).orElseThrow());
    }

    @Test
    void emptyWhenTheBodyCarriesNoReset() {
        String body = quotaBody("Insufficient balance or no resource package. Please recharge.");
        assertEquals(Optional.empty(), ResetTime.in(body));
    }

    @Test
    void traceIdBracketIsNotAResetTime() {
        // The live rate-limit body ends its message with a bracketed compact
        // trace id whose first 14 digits are exactly YYYYMMDDhhmmss — a
        // digit-run parser would read a reset out of it and park a
        // seconds-scale rate limit behind a multi-hour backoff. Only the
        // delimited renderings count as times.
        String rateBody = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"code\":\"1302\","
                + "\"message\":\"[1302][您的账户已达到速率限制，请您控制请求频率]"
                + "[20261211212027e3a81afbbf814c99]\"},\"request_id\":\"20261211212027e3a81afbbf814c99\"}";
        assertEquals(Optional.empty(), ResetTime.in(rateBody));
    }

    @Test
    void emptyForNullAndEmptyPrefixes() {
        assertEquals(Optional.empty(), ResetTime.in(null));
        assertEquals(Optional.empty(), ResetTime.in(""));
    }
}
