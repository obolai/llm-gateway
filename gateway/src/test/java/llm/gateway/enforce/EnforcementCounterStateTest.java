package llm.gateway.enforce;

import llm.contract.KeyPolicy;
import llm.gateway.Metrics;
import llm.gateway.testsupport.LogCapture;
import llm.gateway.testsupport.MutableClock;
import llm.gateway.testsupport.StatefulRedisClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the counters hold once a check and its correction have run, against a
 * Redis that keeps state: a refusal must cost nothing on either counter, a
 * correction must land on the counter its reservation went to, and a tier
 * that was never capped must never get a counter created for it.
 */
class EnforcementCounterStateTest {

    private static final long KEY_ID = 7;
    private static final long TEAM_ID = 3;
    private static final long ESTIMATE_MICROS = 200_000;
    private static final String REQUEST_ID = "req-9";
    /** One second before the UTC day rolls over — the admission stamp of every test here. */
    private static final Instant ADMITTED_AT = Instant.parse("2026-12-09T23:59:59Z");
    private static final Instant NEXT_DAY = ADMITTED_AT.plusSeconds(2);
    private static final DateTimeFormatter DAY_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter MONTH_STAMP =
            DateTimeFormatter.ofPattern("yyyyMM").withZone(ZoneOffset.UTC);

    private Metrics metrics;

    @BeforeEach
    void freshMetrics() {
        metrics = new Metrics();
    }

    @Test
    void teamMonthlyDenyLeavesTheKeyDayCounterUntouched() {
        // The team's month is already spent, so the request is refused — and a
        // refusal must cost the key nothing. A day counter written on the way
        // to that refusal would burn the key's own cap on every refused
        // request, all month, without serving one.
        StatefulRedisClient redis = new StatefulRedisClient();
        redis.seed(monthKey(ADMITTED_AT), 2_500_000);
        Enforcement enforcement = enforcement(redis, Clock.fixed(ADMITTED_AT, ZoneOffset.UTC));

        EnforcementResult result = enforcement.check(policy(500, 250), REQUEST_ID);

        assertEquals(new BudgetExceeded("team-monthly", 2_500_000), result);
        assertFalse(redis.exists(dayKey(ADMITTED_AT)), "a refusal must not create the key's day counter");
        assertEquals(List.of(), redis.writes(), "a refusal writes nothing at all");
    }

    @Test
    void dailyDenyLeavesTheTeamMonthCounterUntouched() {
        // The same rule from the other side: the key's day is spent, so the
        // team's month must be exactly where it was.
        StatefulRedisClient redis = new StatefulRedisClient();
        redis.seed(dayKey(ADMITTED_AT), 5_000_000);
        Enforcement enforcement = enforcement(redis, Clock.fixed(ADMITTED_AT, ZoneOffset.UTC));

        EnforcementResult result = enforcement.check(policy(500, 10_000), REQUEST_ID);

        assertEquals(new BudgetExceeded("daily", 5_000_000), result);
        assertFalse(redis.exists(monthKey(ADMITTED_AT)), "a refusal must not create the team's month counter");
        assertEquals(List.of(), redis.writes(), "a refusal writes nothing at all");
    }

    @Test
    void midnightStraddlingRequestCorrectsTheCounterItReservedOn() {
        // Admitted one second before 00:00 UTC, corrected two seconds after
        // it: the correction belongs to the day the reservation went to. Read
        // from the clock again it would leave day D holding phantom spend for
        // its whole ttl and create day D+1 at a negative balance.
        MutableClock clock = new MutableClock(ADMITTED_AT);
        StatefulRedisClient redis = new StatefulRedisClient();
        Enforcement enforcement = enforcement(redis, clock);

        Allowed admitted = assertInstanceOf(Allowed.class, enforcement.check(policy(500, 10_000), REQUEST_ID));
        clock.advance(Duration.ofSeconds(2));
        enforcement.adjust(policy(500, 10_000), admitted.reservedAt(), 0);

        assertEquals(0, redis.counter(dayKey(ADMITTED_AT)), "the day that reserved it is whole again");
        assertEquals(0, redis.counter(monthKey(ADMITTED_AT)), "the month that reserved it is whole again");
        assertFalse(redis.exists(dayKey(NEXT_DAY)), "the next day is never created by a correction");
    }

    @Test
    void teamOnlyKeyNeverCreatesADayCounter() {
        // No daily cap means no day counter was reserved, so a correction has
        // nothing to correct there. Writing one would drive a counter that
        // never held a reservation below zero.
        StatefulRedisClient redis = new StatefulRedisClient();
        Enforcement enforcement = enforcement(redis, Clock.fixed(ADMITTED_AT, ZoneOffset.UTC));

        Allowed admitted = assertInstanceOf(Allowed.class, enforcement.check(policy(0, 10_000), REQUEST_ID));
        enforcement.adjust(policy(0, 10_000), admitted.reservedAt(), 0);

        assertFalse(redis.exists(dayKey(ADMITTED_AT)), "a tier that was never reserved is never written");
        assertEquals(0, redis.counter(monthKey(ADMITTED_AT)), "the month's reservation came back whole");
    }

    @Test
    void dailyOnlyKeyNeverCreatesAMonthCounter() {
        // The mirror of the team-only key: the month's counter must not come
        // into existence just because a correction ran.
        StatefulRedisClient redis = new StatefulRedisClient();
        Enforcement enforcement = enforcement(redis, Clock.fixed(ADMITTED_AT, ZoneOffset.UTC));

        Allowed admitted = assertInstanceOf(Allowed.class, enforcement.check(policy(500, 0), REQUEST_ID));
        enforcement.adjust(policy(500, 0), admitted.reservedAt(), 0);

        assertFalse(redis.exists(monthKey(ADMITTED_AT)), "a tier that was never reserved is never written");
        assertEquals(0, redis.counter(dayKey(ADMITTED_AT)), "the day's reservation came back whole");
    }

    @Test
    void absurdCapReachesRedisAsAFiniteLimit() {
        // A cap nobody can spend is still a cap: converted past what the
        // counters hold it must stay positive, because a negative limit is
        // read as unlimited — the opposite of what was asked for.
        StatefulRedisClient redis = new StatefulRedisClient();
        Enforcement enforcement = enforcement(redis, Clock.fixed(ADMITTED_AT, ZoneOffset.UTC));

        enforcement.check(policy(Long.MAX_VALUE, 0), REQUEST_ID);

        assertEquals(1, redis.calls().size(), "a capped key is asked about its day counter");
        long keyLimit = Long.parseLong(redis.calls().get(0).args().get(1));
        assertTrue(keyLimit > 0, () -> "the cap must reach Redis as a positive limit, was " + keyLimit);
    }

    @Test
    void aCounterAnOlderBuildDroveNegativeGrantsNoCredit() {
        // The build before this one corrected both counters unconditionally,
        // so a mixed-cap policy drove the unreserved one below zero — and the
        // live Redis still holds such counters. Read as spend credit, one
        // lets a key past a cap no single request could fit under; floored at
        // zero, the cap bites on the first request.
        StatefulRedisClient redis = new StatefulRedisClient();
        redis.seed(dayKey(ADMITTED_AT), -1_000_000);
        Enforcement enforcement = enforcement(redis, Clock.fixed(ADMITTED_AT, ZoneOffset.UTC));

        EnforcementResult result = enforcement.check(policy(1, 0), REQUEST_ID);

        assertEquals(new BudgetExceeded("daily", 10_000), result);
        assertEquals(List.of(), redis.writes(), "a denied request still writes nothing");
    }

    @Test
    void aNegativeCounterIsReadAsZeroAndWrittenUnfloored() {
        // The floor is on the read only: the script must not rewrite a
        // counter it did not author, so the stored value moves by the
        // estimate and the reply reports what the check judged.
        StatefulRedisClient redis = new StatefulRedisClient();
        redis.seed(dayKey(ADMITTED_AT), -1_000_000);
        Enforcement enforcement = enforcement(redis, Clock.fixed(ADMITTED_AT, ZoneOffset.UTC));

        Allowed admitted = assertInstanceOf(Allowed.class, enforcement.check(policy(500, 0), REQUEST_ID));

        assertEquals(ESTIMATE_MICROS, admitted.keyTotalMicros(), "the total judged is never below the estimate");
        assertEquals(-800_000, redis.counter(dayKey(ADMITTED_AT)), "the write side floors nothing");
    }

    private Enforcement enforcement(StatefulRedisClient redis, Clock clock) {
        return new Enforcement(redis, clock, new EnforcementConfig(ESTIMATE_MICROS), metrics,
                LogCapture.silent());
    }

    private static KeyPolicy policy(long dailyCents, long monthlyCents) {
        return new KeyPolicy(KEY_ID, TEAM_ID, "counters", List.of("*"),
                dailyCents, 0, monthlyCents, false);
    }

    private static String dayKey(Instant at) {
        return "budget:" + KEY_ID + ":" + DAY_STAMP.format(at);
    }

    private static String monthKey(Instant at) {
        return "budget:team:" + TEAM_ID + ":" + MONTH_STAMP.format(at);
    }
}
