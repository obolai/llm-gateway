package llm.gateway.testsupport;

import llm.gateway.redis.RedisUnavailableException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The stateful fake is the oracle the budget tests read, so what it models
 * is pinned here: a denied reservation writes nothing, an unlimited tier is
 * never touched, a correction moves exactly the counters it is sent, and a
 * call that finds Redis down leaves the counters alone.
 */
class StatefulRedisClientTest {

    /** Only the header line is read, so these stand in for the real scripts. */
    private static final String CHECK = "-- BUDGET_CHECK.lua\nreturn {0, 0, 0}";
    private static final String ADJUST = "-- BUDGET_ADJUST.lua\nreturn 1";

    private static final String DAY_KEY = "budget:7:20261209";
    private static final String MONTH_KEY = "budget:team:1:202612";

    @Test
    void aDeniedReservationWritesNothing() {
        // Two tiers, the second one already spent: the reply names the tier
        // that denied, and neither counter moves.
        StatefulRedisClient redis = new StatefulRedisClient();
        redis.seed(MONTH_KEY, 500_000);

        List<Long> reply = redis.evalLongs(CHECK, List.of(DAY_KEY, MONTH_KEY),
                List.of("200000", "1000000", "500000", "144000000", "3456000000"));

        assertEquals(List.of(-2L, 0L, 0L), reply);
        assertEquals(List.of(), redis.writes());
        assertFalse(redis.exists(DAY_KEY));
    }

    @Test
    void anUnlimitedTierIsNeitherReadNorWritten() {
        // A limit of 0 means that counter is not asked about at all: it must
        // not come into existence, while the capped tier still reserves.
        StatefulRedisClient redis = new StatefulRedisClient();

        List<Long> reply = redis.evalLongs(CHECK, List.of(DAY_KEY, MONTH_KEY),
                List.of("200000", "0", "1000000", "144000000", "3456000000"));

        assertEquals(List.of(0L, 0L, 200_000L), reply);
        assertFalse(redis.exists(DAY_KEY));
        assertEquals(200_000L, redis.counter(MONTH_KEY));
    }

    @Test
    void aCorrectionMovesExactlyTheCountersItIsSent() {
        // The delta lands on the key the call names, by exactly that much,
        // and the key's ttl is set to the one sent beside it.
        StatefulRedisClient redis = new StatefulRedisClient();
        redis.seed(DAY_KEY, 200_000);

        redis.evalLong(ADJUST, List.of(DAY_KEY), List.of("-200000", "144000000"));

        assertEquals(0L, redis.counter(DAY_KEY));
        assertEquals(144_000_000L, redis.ttl(DAY_KEY));
        assertFalse(redis.exists(MONTH_KEY));
    }

    @Test
    void anUnreachableKeyThrowsBeforeAnythingIsWritten() {
        // Taking Redis down must leave the counters exactly as they were:
        // the call dies before the script could run.
        StatefulRedisClient redis = new StatefulRedisClient(Set.of("budget:team:"));

        assertThrows(RedisUnavailableException.class, () -> redis.evalLongs(CHECK,
                List.of(DAY_KEY, MONTH_KEY),
                List.of("200000", "1000000", "1000000", "144000000", "3456000000")));

        assertEquals(List.of(), redis.writes());
    }

    @Test
    void aNegativeCounterIsReadAsZeroAndWrittenUnfloored() {
        // The fake is the oracle the budget tests read, so it mirrors the
        // script's math.max on both reads — and the absence of one on the
        // write, which must leave the stored counter where INCRBY puts it.
        StatefulRedisClient redis = new StatefulRedisClient();
        redis.seed(DAY_KEY, -1_000_000);

        List<Long> reply = redis.evalLongs(CHECK, List.of(DAY_KEY, MONTH_KEY),
                List.of("200000", "10000000", "0", "144000000", "3456000000"));

        assertEquals(List.of(0L, 200_000L, 0L), reply);
        assertEquals(-800_000L, redis.counter(DAY_KEY));
        assertFalse(redis.exists(MONTH_KEY));
    }
}
