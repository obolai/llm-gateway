package llm.gateway.enforce;

import llm.contract.KeyPolicy;
import llm.gateway.Metrics;
import llm.gateway.testsupport.FakeRedisClient;
import llm.gateway.testsupport.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins for the post-response correction: the delta is actual spend minus
 * the reserved estimate (negative when the estimate over-reserved), it is
 * applied to the counters the check reserved — and only those — in one
 * atomic call with their own TTLs, and a failing correction is counted and
 * swallowed — the response it follows is already gone.
 */
class EnforcementAdjustTest {

    private static final long KEY_ID = 7;
    private static final long TEAM_ID = 3;
    private static final long ESTIMATE_MICROS = 200_000;
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-12-09T12:34:56.789Z"), ZoneOffset.UTC);

    private Metrics metrics;

    @BeforeEach
    void freshMetrics() {
        metrics = new Metrics();
    }

    @Test
    void overEstimateSendsThePositiveDeltaToBothCounters() {
        // 650,000 actual against a 200,000 reservation: both the key's day
        // and the team's month move by 450,000, in one call, each stamped
        // with the TTL that outlives its window.
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());

        enforcement(redis).adjust(policy(500, 10_000), CLOCK.instant(), 650_000);

        List<FakeRedisClient.Call> calls = redis.calls();
        assertEquals(1, calls.size());
        assertEquals(List.of("budget:" + KEY_ID + ":20261209",
                "budget:team:" + TEAM_ID + ":202612"), calls.get(0).keys());
        assertEquals(List.of("450000", "144000000", "3456000000"), calls.get(0).args());
    }

    @Test
    void zeroSpendReleasesTheWholeReservation() {
        // A response with no usage (the client left) releases exactly the
        // estimate: the delta is negative and brings both counters back
        // down, so an abandoned request does not eat budget.
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());

        enforcement(redis).adjust(policy(500, 10_000), CLOCK.instant(), 0);

        assertEquals(List.of("-200000", "144000000", "3456000000"), redis.calls().get(0).args());
    }

    @Test
    void exactEstimateStillRefreshesBothCounters() {
        // A zero delta is still one call: INCRBY 0 is a no-op on the value
        // but the script's PEXPIRE keeps an in-use counter from expiring
        // mid-window.
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());

        enforcement(redis).adjust(policy(500, 10_000), CLOCK.instant(), ESTIMATE_MICROS);

        assertEquals(List.of("0", "144000000", "3456000000"), redis.calls().get(0).args());
    }

    @Test
    void correctionNamesTheInstantTheCheckStampedNotTheClockNow() {
        // The correction must reach the counter the reservation went to: the
        // keys are derived from the instant the check stamped, not from the
        // clock as it stands when the response is done.
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());
        Instant admittedAt = Instant.parse("2026-12-08T23:59:59Z");

        enforcement(redis).adjust(policy(500, 10_000), admittedAt, 650_000);

        assertEquals(List.of("budget:" + KEY_ID + ":20261208",
                "budget:team:" + TEAM_ID + ":202612"), redis.calls().get(0).keys());
    }

    @Test
    void correctionSendsOnlyTheCountersTheCheckReserved() {
        // A key with no daily cap reserved no day counter, so the correction
        // must not name one — sending it would create a counter that never
        // held a reservation and drive it below zero.
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());

        enforcement(redis).adjust(policy(0, 10_000), CLOCK.instant(), 650_000);

        assertEquals(List.of("budget:team:" + TEAM_ID + ":202612"), redis.calls().get(0).keys());
        assertEquals(List.of("450000", "3456000000"), redis.calls().get(0).args());
    }

    @Test
    void adjustScriptShipsVerbatim() {
        // The correction is one script over the counters it is sent, each
        // with its own TTL; pinned against this independent copy so any
        // edit shows up as a diff.
        String adjust = """
                -- BUDGET_ADJUST.lua   KEYS = the counters the check reserved  ARGV: delta_micros, one ttl_ms per key
                -- a tier that was never reserved is never sent here, so no correction can create its counter
                -- INCRBY takes ARGV[1] raw: a Lua number is formatted %.17g and a large one arrives in exponent form
                for i = 1, #KEYS do
                  redis.call('INCRBY', KEYS[i], ARGV[1])
                  redis.call('PEXPIRE', KEYS[i], tonumber(ARGV[i + 1]))
                end
                return 1
                """;
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());

        enforcement(redis).adjust(policy(500, 10_000), CLOCK.instant(), 650_000);

        assertEquals(adjust, redis.calls().get(0).script());
    }

    @Test
    void unlimitedPolicyAdjustsNothing() {
        // Nothing was reserved for a key with no caps, so there is nothing
        // to correct — adjust, like check, leaves Redis untouched.
        FakeRedisClient redis = new FakeRedisClient(List.of(), Set.of());

        enforcement(redis).adjust(policy(0, 0), CLOCK.instant(), 650_000);

        assertEquals(List.of(), redis.calls());
    }

    @Test
    void failingAdjustmentIsCountedAndNeverThrown() {
        // The correction trails a served response; an unreachable Redis
        // here is logged and counted, and must not propagate.
        FakeRedisClient redis = new FakeRedisClient(List.of(), Set.of("budget:"));

        assertDoesNotThrow(() -> enforcement(redis).adjust(policy(500, 10_000), CLOCK.instant(), 650_000));

        assertEquals(1, counter(metrics.render(), "gateway_budget_adjust_failures_total"));
    }

    private Enforcement enforcement(FakeRedisClient redis) {
        return new Enforcement(redis, CLOCK, new EnforcementConfig(ESTIMATE_MICROS), metrics,
                LogCapture.silent());
    }

    private static KeyPolicy policy(long dailyCents, long monthlyCents) {
        return new KeyPolicy(KEY_ID, TEAM_ID, "enforce", List.of("*"),
                dailyCents, 0, monthlyCents, false);
    }

    /** The value of one counter line of the rendered registry, 0 when absent. */
    private static long counter(String rendered, String name) {
        for (String line : rendered.split("\n")) {
            if (line.startsWith(name + " ")) {
                return Long.parseLong(line.substring(name.length() + 1));
            }
        }
        return 0;
    }
}
