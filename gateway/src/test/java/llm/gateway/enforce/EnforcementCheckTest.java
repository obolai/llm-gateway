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

        assertEquals(new Allowed(0, 0, 0, 0, CLOCK.instant()), result);
        assertEquals(List.of(), redis.calls());
    }

    @Test
    void cappedPolicySendsExactScriptsKeysAndArguments() {
        // Every dimension is one call with fully determined coordinates: the
        // rate window on its own key, then both budget counters in a single
        // call carrying the estimate, both caps and both TTLs.
        FakeRedisClient redis = new FakeRedisClient(List.of(0L),
                List.of(List.of(0L, 250_000L, 1_400_000L)), Set.of());

        EnforcementResult result =
                enforcement(redis).check(policy(60, 500, 10_000), REQUEST_ID);

        assertEquals(new Allowed(250_000, 5_000_000, 1_400_000, 100_000_000, CLOCK.instant()), result);
        List<FakeRedisClient.Call> calls = redis.calls();
        assertEquals(2, calls.size());
        assertEquals(List.of("rl:" + KEY_ID), calls.get(0).keys());
        assertEquals(List.of(String.valueOf(CLOCK.millis()), "60000", "60", REQUEST_ID),
                calls.get(0).args());
        assertEquals(List.of("budget:" + KEY_ID + ":20261209", "budget:team:" + TEAM_ID + ":202612"),
                calls.get(1).keys());
        assertEquals(List.of("200000", "5000000", "100000000", "144000000", "3456000000"),
                calls.get(1).args());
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
                -- BUDGET_CHECK.lua   KEYS[1]=key day, KEYS[2]=team month  ARGV: estimate, key_limit, team_limit, day_ttl, month_ttl
                -- replies {0, key_total, team_total} on allow, {-1,0,0} on a key deny, {-2,0,0} on a team deny
                -- a tier whose limit is 0 is unlimited: never read, never written; a deny writes nothing
                -- both reads floor at 0, so a counter a past build drove negative grants no credit; writes are untouched
                -- INCRBY takes ARGV[1] raw: a Lua number is formatted %.17g and a large one arrives in exponent form
                local estimate = tonumber(ARGV[1])
                local key_limit = tonumber(ARGV[2])
                local team_limit = tonumber(ARGV[3])
                local key_total = 0
                local team_total = 0
                if key_limit > 0 then
                  key_total = math.max(0, tonumber(redis.call('GET', KEYS[1]) or '0')) + estimate
                  if key_total > key_limit then return {-1, 0, 0} end
                end
                if team_limit > 0 then
                  team_total = math.max(0, tonumber(redis.call('GET', KEYS[2]) or '0')) + estimate
                  if team_total > team_limit then return {-2, 0, 0} end
                end
                if key_limit > 0 then
                  redis.call('INCRBY', KEYS[1], ARGV[1])
                  redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[4]))
                end
                if team_limit > 0 then
                  redis.call('INCRBY', KEYS[2], ARGV[1])
                  redis.call('PEXPIRE', KEYS[2], tonumber(ARGV[5]))
                end
                return {0, key_total, team_total}
                """;
        FakeRedisClient redis = new FakeRedisClient(List.of(0L), List.of(List.of(0L, 0L, 0L)), Set.of());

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

        assertEquals(new Allowed(0, 0, 0, 0, CLOCK.instant()), result);
        assertEquals(1, redis.calls().size());
    }

    @Test
    void dailyDenyCarriesTheCapThatWasHit() {
        // A denial reports which cap ran out and its size in micros, so the
        // caller can name the dollar figure; the -1 reply path is the one
        // that consumed nothing.
        FakeRedisClient redis = new FakeRedisClient(List.of(), List.of(List.of(-1L, 0L, 0L)), Set.of());

        EnforcementResult result = enforcement(redis).check(policy(0, 100, 0), REQUEST_ID);

        assertEquals(new BudgetExceeded("daily", 1_000_000), result);
        assertEquals(1, redis.calls().size());
    }

    @Test
    void teamDenySurfacesFromTheSameCall() {
        // Both counters are judged in one call, so the team's denial is a
        // verdict code in its reply — not a second roundtrip that would
        // leave the key's day already reserved.
        FakeRedisClient redis = new FakeRedisClient(List.of(), List.of(List.of(-2L, 0L, 0L)), Set.of());

        EnforcementResult result = enforcement(redis).check(policy(0, 100, 250), REQUEST_ID);

        assertEquals(new BudgetExceeded("team-monthly", 2_500_000), result);
        assertEquals(1, redis.calls().size());
    }

    @Test
    void keyJustBelowEightyPercentStaysSilent() {
        // 799,900 of a 1,000,000 cap is 79.99%: the alert exists to give
        // headroom before refusals, so it must not fire early.
        FakeRedisClient redis =
                new FakeRedisClient(List.of(), List.of(List.of(0L, 799_900L, 0L)), Set.of());

        EnforcementResult result = enforcement(redis).check(policy(0, 100, 0), REQUEST_ID);

        assertEquals(new Allowed(799_900, 1_000_000, 0, 0, CLOCK.instant()), result);
        assertEquals(0, counter(metrics.render(), "gateway_budget_soft_alerts_total"));
    }

    @Test
    void keyAtExactlyEightyPercentAlertsOnce() {
        // 800,000 × 10 = 1,000,000 × 8: the boundary itself alerts, once.
        FakeRedisClient redis =
                new FakeRedisClient(List.of(), List.of(List.of(0L, 800_000L, 0L)), Set.of());

        enforcement(redis).check(policy(0, 100, 0), REQUEST_ID);

        assertEquals(1, counter(metrics.render(), "gateway_budget_soft_alerts_total"));
    }

    @Test
    void teamAtExactlyEightyPercentAlertsOnce() {
        // The team tier has its own threshold against its own cap.
        FakeRedisClient redis =
                new FakeRedisClient(List.of(), List.of(List.of(0L, 0L, 800_000L)), Set.of());

        enforcement(redis).check(policy(0, 0, 100), REQUEST_ID);

        assertEquals(1, counter(metrics.render(), "gateway_budget_soft_alerts_total"));
    }

    @Test
    void bothTiersCrossingEightyPercentAlertTwice() {
        // One line and one counter increment per qualifying tier.
        FakeRedisClient redis =
                new FakeRedisClient(List.of(), List.of(List.of(0L, 800_000L, 800_000L)), Set.of());

        enforcement(redis).check(policy(0, 100, 100), REQUEST_ID);

        assertEquals(2, counter(metrics.render(), "gateway_budget_soft_alerts_total"));
    }

    @Test
    void unreachableRateLimiterDegradesToUnlimited() {
        // A lost limiter must not become an outage: the rpm call throws,
        // the request is counted as degraded, and the budgets — reachable
        // here — still gate it, so it is admitted with its reservation.
        FakeRedisClient redis = new FakeRedisClient(List.of(), List.of(List.of(0L, 250_000L, 0L)),
                Set.of("rl:"));

        EnforcementResult result = enforcement(redis).check(policy(60, 100, 0), REQUEST_ID);

        assertEquals(new Allowed(250_000, 1_000_000, 0, 0, CLOCK.instant()), result);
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
    void aReplyTheScriptNeverWritesFailsClosed() {
        // A reply of the wrong shape carries no verdict, and spend that
        // cannot be checked must not be admitted on a guess.
        FakeRedisClient redis = new FakeRedisClient(List.of(), List.of(List.of(0L)), Set.of());

        EnforcementResult result = enforcement(redis).check(policy(0, 100, 0), REQUEST_ID);

        EnforcementUnavailable unavailable = assertInstanceOf(EnforcementUnavailable.class, result);
        assertEquals("redis unavailable", unavailable.cause());
    }

    @Test
    void aVerdictCodeTheScriptNeverWritesFailsClosed() {
        // The same rule for the one field that carries the verdict: the
        // script answers 0, -1 or -2 and nothing else, so a -3 — or any
        // other code — is no verdict at all. Admitting it would spend a cap
        // that was never judged.
        for (long code : List.of(-3L, 1L)) {
            FakeRedisClient redis = new FakeRedisClient(List.of(), List.of(List.of(code, 0L, 0L)), Set.of());

            EnforcementResult result = enforcement(redis).check(policy(0, 100, 0), REQUEST_ID);

            EnforcementUnavailable unavailable = assertInstanceOf(EnforcementUnavailable.class, result);
            assertEquals("redis unavailable", unavailable.cause());
        }
    }

    @Test
    void rateOnlyPolicyWithRedisDownStillAdmits() {
        // The degradation split's third leg: no budgets exist, so an
        // unreachable limiter degrades to unlimited and nothing else
        // refuses the request.
        FakeRedisClient redis = new FakeRedisClient(List.of(), Set.of("rl:"));

        EnforcementResult result = enforcement(redis).check(policy(120, 0, 0), REQUEST_ID);

        assertEquals(new Allowed(0, 0, 0, 0, CLOCK.instant()), result);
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
