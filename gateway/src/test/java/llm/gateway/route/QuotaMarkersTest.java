package llm.gateway.route;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Quota classification is substring matching over a bounded body prefix:
 * the provider renders its exhaustion code both as a dedicated "code" field
 * and bracketed inside the message text, so a bare code matches either
 * rendering and any one marker matching means quota exhaustion. A false
 * positive is expensive — it parks a healing rate limit behind a
 * multi-hour backoff — so the rate family and unmarked bodies must not trip
 * it.
 */
class QuotaMarkersTest {

    private static final QuotaMarkers GLM = new QuotaMarkers(List.of(
            "1113", "1308", "1309", "1310", "1311", "1313", "1314", "1315",
            "1316", "1317", "1318", "1319", "1320", "1321"));

    /** Documented quota-exhaustion body, inside the envelope the deployed
     * endpoint was observed using (2026-12-11). */
    private static final String QUOTA_BODY = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\","
            + "\"code\":\"1113\",\"message\":\"Insufficient balance or no resource package. "
            + "Please recharge.\"},\"request_id\":\"20261211220007e3a81afbbf814c99\"}";

    /** Live-observed per-minute rate limit (code 1302); heals in seconds. */
    private static final String RATE_BODY = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\","
            + "\"code\":\"1302\",\"message\":\"[1302][您的账户已达到速率限制，请您控制请求频率]"
            + "[20261211212027e3a81afbbf814c99]\"},\"request_id\":\"20261211212027e3a81afbbf814c99\"}";

    @Test
    void matchesTheQuotaBody() {
        assertTrue(GLM.matches(QUOTA_BODY));
    }

    @Test
    void doesNotMatchTheRateBody() {
        assertFalse(GLM.matches(RATE_BODY));
    }

    @Test
    void doesNotMatchAnUnmarkedBody() {
        assertFalse(GLM.matches("{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\","
                + "\"message\":\"too many requests\"}}"));
        // A provider with no marker row classifies nothing as quota — its
        // 429s keep ordinary failure accounting.
        assertFalse(QuotaMarkers.none().matches(QUOTA_BODY));
    }
}
