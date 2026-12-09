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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Pins for the admission-time check: which Redis calls a policy causes
 * (unlimited means none), the exact keys and arguments each call carries,
 * how denies surface as results, the 80% soft-alert boundary, and how an
 * unreachable Redis splits — open for the rate limiter, closed for budgets.
 */
class EnforcementCheckTest {

    private static final long KEY_ID = 7;
    private static final long TEAM_ID = 3;
    private static final long ESTIMATE_MICROS = 200_000;
    private static final String REQUEST_ID = "req-9";
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-12-09T12:34:56.789Z"), ZoneOffset.UTC);

    private Metrics metrics;

    @BeforeEach
    void freshMetrics() {
        metrics = new Metrics();
    }

    @Test
    void unlimitedPolicyCausesNoRedisCalls() {
        // No rpm, no daily cap, no team cap: the request must pass without
        // Redis being asked anything — enforcement never sits in the path
        // of an unlimited key.
        FakeRedisClient redis = new FakeRedisClient(List.of(), Set.of());

        EnforcementResult result = enforcement(redis).check(policy(0, 0, 0), REQUEST_ID);

        assertEquals(new Allowed(0, 0, 0, 0), result);
        assertEquals(List.of(), redis.calls());
    }

    @Test
    void cappedPolicySendsExactScriptsKeysAndArguments() {
        // Every dimension is one call with fully determined coordinates:
        // keys carry the key id and the fixed clock's UTC day/month stamps,
        // arguments the estimate, the cap in micros, and the TTLs.
        FakeRedisClient redis =
                new FakeRedisClient(List.of(0L, 250_000L, 1_400_000L), Set.of());

        EnforcementResult result =
                enforcement(redis).check(policy(60, 500, 10_000), REQUEST_ID);

        assertEquals(new Allowed(250_000, 5_000_000, 1_400_000, 100_000_000), result);
        List<FakeRedisClient.Call> calls = redis.calls();
        assertEquals(3, calls.size());
        assertEquals(List.of("rl:" + KEY_ID), calls.get(0).keys());
        assertEquals(List.of(String.valueOf(CLOCK.millis()), "60000", "60", REQUEST_ID),
                calls.get(0).args());
        assertEquals(List.of("budget:" + KEY_ID + ":20261209"), calls.get(1).keys());
        assertEquals(List.of("200000", "5000000", "144000000"), calls.get(1).args());
        assertEquals(List.of("budget:team:" + TEAM_ID + ":202612"), calls.get(2).keys());
        assertEquals(List.of("200000", "100000000", "3456000000"), calls.get(2).args());
    }

    @Test
    void scriptsShipVerbatimAsTheAtomicityContract() {
        // The Lua bodies are the atomicity decision, pinned byte for byte
        // against this independent copy: a deny returns before any write,
        // so it consumes nothing. Any edit must show up as a diff here.
        String rate = """
                -- RATE.lua   KEYS[1]=rl:{keyId}  ARGV: now_ms, window_ms(60000), rpm, request_id
                -- returns retry_after_ms on deny, 0 on allow
                redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, tonumber(ARGV[1]) - tonumber(ARGV[2]))
                if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[3]) then
                  local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
                  local retry = tonumber(ARGV[2])
                  if oldest[2] then retry = math.max(1, tonumber(oldest[2]) + tonumber(ARGV[2]) - tonumber(ARGV[1])) end
                  return retry
                end
                redis.call('ZADD', KEYS[1], tonumber(ARGV[1]), ARGV[4])
                redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[2]) + 10000)
                return 0
                """;
        String budgetCheck = """
                -- BUDGET_CHECK.lua   KEYS[1]=counter  ARGV: estimate_micros, limit_micros(<=0 = unlimited), ttl_ms
                -- returns -1 on deny, else the new total (>= 0); a denied request consumes nothing
                local current = tonumber(redis.call('GET', KEYS[1]) or '0')
                local nxt = current + tonumber(ARGV[1])
                if tonumber(ARGV[2]) > 0 and nxt > tonumber(ARGV[2]) then return -1 end
                redis.call('INCRBY', KEYS[1], tonumber(ARGV[1]))
                redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[3]))
                return nxt
                """;
        FakeRedisClient redis = new FakeRedisClient(List.of(0L, 0L), Set.of());

        enforcement(redis).check(policy(10, 100, 0), REQUEST_ID);

        List<FakeRedisClient.Call> calls = redis.calls();
        assertEquals(rate, calls.get(0).script());
        assertEquals(budgetCheck, calls.get(1).script());
    }

    @Test
    void rateDenyReturnsTheWaitAndSkipsTheBudgets() {
        // The scripts answer in a fixed order; a rate denial ends the check
        // before any budget is reserved.
        FakeRedisClient redis = new FakeRedisClient(List.of(7_500L), Set.of());

        EnforcementResult result =
                enforcement(redis).check(policy(120, 500, 10_000), REQUEST_ID);

        assertEquals(new RateLimited(7_500), result);
        assertEquals(1, redis.calls().size());
    }

    @Test
    void rateAllowOfZeroPassesStraightThrough() {
        // 0 is the script's allow reply; an rpm-only policy then has
        // nothing left to check.
        FakeRedisClient redis = new FakeRedisClient(List.of(0L), Set.of());

        EnforcementResult result = enforcement(redis).check(policy(120, 0, 0), REQUEST_ID);

        assertEquals(new Allowed(0, 0, 0, 0), result);
        assertEquals(1, redis.calls().size());
    }

    @Test
    void dailyDenyCarriesTheCapThatWasHit() {
        // A denial reports which cap ran out and its size in micros, so the
        // caller can name the dollar figure; the -1 reply path is the one
        // that consumed nothing.
        FakeRedisClient redis = new FakeRedisClient(List.of(-1L), Set.of());

        EnforcementResult result = enforcement(redis).check(policy(0, 100, 0), REQUEST_ID);

        assertEquals(new BudgetExceeded("daily", 1_000_000), result);
        assertEquals(1, redis.calls().size());
    }

    @Test
    void teamDenySurfacesAfterTheDailyReservation() {
        // The key's day is checked before the team's month, so a team
        // denial is a second call whose reply is -1.
        FakeRedisClient redis = new FakeRedisClient(List.of(60_000L, -1L), Set.of());

        EnforcementResult result = enforcement(redis).check(policy(0, 100, 250), REQUEST_ID);

        assertEquals(new BudgetExceeded("team-monthly", 2_500_000), result);
        assertEquals(2, redis.calls().size());
    }

    @Test
    void keyJustBelowEightyPercentStaysSilent() {
        // 799,900 of a 1,000,000 cap is 79.99%: the alert exists to give
        // headroom before refusals, so it must not fire early.
        FakeRedisClient redis = new FakeRedisClient(List.of(799_900L), Set.of());

        EnforcementResult result = enforcement(redis).check(policy(0, 100, 0), REQUEST_ID);

        assertEquals(new Allowed(799_900, 1_000_000, 0, 0), result);
        assertEquals(0, counter(metrics.render(), "gateway_budget_soft_alerts_total"));
    }

    @Test
    void keyAtExactlyEightyPercentAlertsOnce() {
        // 800,000 × 10 = 1,000,000 × 8: the boundary itself alerts, once.
        FakeRedisClient redis = new FakeRedisClient(List.of(800_000L), Set.of());

        enforcement(redis).check(policy(0, 100, 0), REQUEST_ID);

        assertEquals(1, counter(metrics.render(), "gateway_budget_soft_alerts_total"));
    }

    @Test
    void teamAtExactlyEightyPercentAlertsOnce() {
        // The team tier has its own threshold against its own cap.
        FakeRedisClient redis = new FakeRedisClient(List.of(800_000L), Set.of());

        enforcement(redis).check(policy(0, 0, 100), REQUEST_ID);

        assertEquals(1, counter(metrics.render(), "gateway_budget_soft_alerts_total"));
    }

    @Test
    void bothTiersCrossingEightyPercentAlertTwice() {
        // One line and one counter increment per qualifying tier.
        FakeRedisClient redis = new FakeRedisClient(List.of(800_000L, 800_000L), Set.of());

        enforcement(redis).check(policy(0, 100, 100), REQUEST_ID);

        assertEquals(2, counter(metrics.render(), "gateway_budget_soft_alerts_total"));
    }

    @Test
    void unreachableRateLimiterDegradesToUnlimited() {
        // A lost limiter must not become an outage: the rpm call throws,
        // the request is counted as degraded, and the budgets — reachable
        // here — still gate it, so it is admitted with its reservation.
        FakeRedisClient redis = new FakeRedisClient(List.of(250_000L), Set.of("rl:"));

        EnforcementResult result = enforcement(redis).check(policy(60, 100, 0), REQUEST_ID);

        assertEquals(new Allowed(250_000, 1_000_000, 0, 0), result);
        assertEquals(2, redis.calls().size());
        assertEquals(1, counter(metrics.render(), "gateway_enforcement_degraded_total"));
    }

    @Test
    void unreachableBudgetCounterFailsClosed() {
        // Spend that cannot be checked must not be admitted; this is the
        // one refusal that is the enforcement system's own fault, and it
        // is not counted as a rate-limiter degradation.
        FakeRedisClient redis = new FakeRedisClient(List.of(), Set.of("budget:"));

        EnforcementResult result = enforcement(redis).check(policy(0, 100, 0), REQUEST_ID);

        EnforcementUnavailable unavailable = assertInstanceOf(EnforcementUnavailable.class, result);
        assertEquals("redis unavailable", unavailable.cause());
        assertEquals(0, counter(metrics.render(), "gateway_enforcement_degraded_total"));
    }

    @Test
    void rateOnlyPolicyWithRedisDownStillAdmits() {
        // The degradation split's third leg: no budgets exist, so an
        // unreachable limiter degrades to unlimited and nothing else
        // refuses the request.
        FakeRedisClient redis = new FakeRedisClient(List.of(), Set.of("rl:"));

        EnforcementResult result = enforcement(redis).check(policy(120, 0, 0), REQUEST_ID);

        assertEquals(new Allowed(0, 0, 0, 0), result);
        assertEquals(1, redis.calls().size());
        assertEquals(1, counter(metrics.render(), "gateway_enforcement_degraded_total"));
    }

    private Enforcement enforcement(FakeRedisClient redis) {
        return new Enforcement(redis, CLOCK, new EnforcementConfig(ESTIMATE_MICROS), metrics,
                LogCapture.silent());
    }

    private static KeyPolicy policy(int rpmLimit, long dailyCents, long monthlyCents) {
        return new KeyPolicy(KEY_ID, TEAM_ID, "enforce", List.of("*"),
                dailyCents, rpmLimit, monthlyCents, false);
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
