package llm.gateway.enforce;

import llm.contract.KeyPolicy;
import llm.gateway.Metrics;
import llm.gateway.redis.RedisClient;
import llm.gateway.redis.RedisUnavailableException;
import llm.log.Log;
import llm.log.LogLevel;

import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Admission-time rate and budget enforcement over Redis: one atomic Lua
 * script per dimension, so a deny never leaves partial state behind. The
 * rate script counts a request only when it admits it; a budget script
 * that denies consumes nothing — concurrent requests under the same key
 * see consistent counters, and a refused request never shrinks anyone's
 * remaining budget.
 *
 * <p>Dimensions are checked in a fixed order — requests-per-minute, the
 * key's daily cap, the team's monthly cap — and a dimension whose limit is
 * 0 is unlimited: it is not asked at all. A key that is unlimited
 * everywhere causes zero Redis calls.
 *
 * <p>An unreachable Redis fails the two kinds of dimension differently. The
 * rate limiter fails open (logged, counted, request continues to its
 * budgets): a lost limiter degrading to unlimited is an acceptable minute,
 * while a lost limiter blocking every request is an outage. A budget
 * counter fails closed into {@link EnforcementUnavailable}: spend that
 * cannot be checked must not be admitted.
 *
 * <p>After the response, {@link #adjust} corrects both counters by
 * actual − estimate. Its failures are logged and counted, never thrown —
 * the response is already served, and a correction must not break anything
 * behind it.
 *
 * <p>Every line this class writes goes through the injected service
 * logger, so its threshold follows the deployment's log level; the
 * check-path lines carry the request id, the adjust line rides without
 * one (it is emitted after the request it belongs to has ended).
 */
public final class Enforcement {

    /** The window the rate script prunes by and every retry is measured against. */
    private static final long RATE_WINDOW_MS = 60_000L;

    /** A day counter must outlive the UTC day it names, however early in the day it was created. */
    private static final long DAY_COUNTER_TTL_MS = 144_000_000L;

    /** A month counter must outlive its UTC month (up to 31 days), however early it was created. */
    private static final long MONTH_COUNTER_TTL_MS = 3_456_000_000L;

    /** The budget script's deny reply; totals are always >= 0. */
    private static final long DENIED = -1;

    /** The one cause an unavailable result names: stable text, never raw Redis output. */
    private static final String REDIS_UNAVAILABLE = "redis unavailable";

    /** Counter stamps come from the clock's instant, pinned to UTC so caps reset at 00:00 UTC. */
    private static final DateTimeFormatter DAY_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter MONTH_STAMP =
            DateTimeFormatter.ofPattern("yyyyMM").withZone(ZoneOffset.UTC);

    /**
     * Sliding-window request rate. Expired members are pruned first, so
     * ZCARD is exactly the requests inside the last window; on deny the
     * request is never added, and the key's TTL outlives the window so an
     * idle key disappears on its own.
     */
    private static final String RATE_SCRIPT = """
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

    /**
     * Budget reservation. Read, judged, and written inside one script so
     * two concurrent requests cannot both spend the last of a cap; a deny
     * returns before any write, so it consumes nothing.
     */
    private static final String BUDGET_CHECK_SCRIPT = """
            -- BUDGET_CHECK.lua   KEYS[1]=counter  ARGV: estimate_micros, limit_micros(<=0 = unlimited), ttl_ms
            -- returns -1 on deny, else the new total (>= 0); a denied request consumes nothing
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            local nxt = current + tonumber(ARGV[1])
            if tonumber(ARGV[2]) > 0 and nxt > tonumber(ARGV[2]) then return -1 end
            redis.call('INCRBY', KEYS[1], tonumber(ARGV[1]))
            redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[3]))
            return nxt
            """;

    /**
     * Post-response correction of both counters in one script: the key's
     * day and the team's month move by the same delta, or neither does.
     */
    private static final String BUDGET_ADJUST_SCRIPT = """
            -- BUDGET_ADJUST.lua   KEYS[1],KEYS[2]=key+team counters  ARGV: delta_micros, day_ttl_ms, month_ttl_ms
            for i = 1, 2 do
              redis.call('INCRBY', KEYS[i], tonumber(ARGV[1]))
              redis.call('PEXPIRE', KEYS[i], tonumber(ARGV[i + 1]))
            end
            return 1
            """;

    private final RedisClient redis;
    private final Clock clock;
    private final EnforcementConfig cfg;
    private final Metrics metrics;
    private final Log log;

    public Enforcement(RedisClient redis, Clock clock, EnforcementConfig cfg, Metrics metrics, Log log) {
        this.redis = redis;
        this.clock = clock;
        this.cfg = cfg;
        this.metrics = metrics;
        this.log = log;
    }

    /** Runs every dimension the policy caps, in order, and reports the verdict. */
    public EnforcementResult check(KeyPolicy policy, String requestId) {
        long retryAfterMs = admitByRate(policy, requestId);
        if (retryAfterMs > 0) {
            return new RateLimited(retryAfterMs);
        }
        long keyLimit = Money.centsToMicros(policy.dailyBudgetCents());
        long teamLimit = Money.centsToMicros(policy.monthlyBudgetCents());
        long keyTotal = 0;
        long teamTotal = 0;
        try {
            if (keyLimit > 0) {
                keyTotal = reserve(dayCounterKey(policy), keyLimit, DAY_COUNTER_TTL_MS);
                if (keyTotal == DENIED) {
                    return new BudgetExceeded("daily", keyLimit);
                }
            }
            if (teamLimit > 0) {
                teamTotal = reserve(monthCounterKey(policy), teamLimit, MONTH_COUNTER_TTL_MS);
                if (teamTotal == DENIED) {
                    return new BudgetExceeded("team-monthly", teamLimit);
                }
            }
        } catch (RedisUnavailableException e) {
            log.log(LogLevel.WARN, "enforcement_unavailable", e,
                    "keyId", policy.keyId(), "requestId", requestId);
            return new EnforcementUnavailable(REDIS_UNAVAILABLE);
        }
        softAlert("key", policy.keyId(), keyTotal, keyLimit, requestId);
        softAlert("team", policy.teamId(), teamTotal, teamLimit, requestId);
        return new Allowed(keyTotal, keyLimit, teamTotal, teamLimit);
    }

    /** Corrects both counters by actual − estimate; never throws, whatever Redis answers. */
    public void adjust(KeyPolicy policy, long actualMicros) {
        if (policy.dailyBudgetCents() <= 0 && policy.monthlyBudgetCents() <= 0) {
            return; // nothing was reserved, so there is nothing to correct
        }
        long deltaMicros = actualMicros - cfg.estimateMicros();
        try {
            redis.evalLong(BUDGET_ADJUST_SCRIPT,
                    List.of(dayCounterKey(policy), monthCounterKey(policy)),
                    List.of(Long.toString(deltaMicros),
                            Long.toString(DAY_COUNTER_TTL_MS),
                            Long.toString(MONTH_COUNTER_TTL_MS)));
        } catch (RedisUnavailableException e) {
            // The response is already served; the correction must not reach
            // the caller. The reserved estimate stays standing, so the
            // error this leaves behind is bounded by one estimate.
            metrics.budgetAdjustFailure();
            log.log(LogLevel.WARN, "budget_adjust_failed", e, "keyId", policy.keyId(),
                    "deltaMicros", deltaMicros);
        }
    }

    /**
     * The rate answer: milliseconds to wait, 0 when the request fits the
     * window. An unreachable limiter answers 0 — degraded, logged,
     * counted — and the request still faces its budgets.
     */
    private long admitByRate(KeyPolicy policy, String requestId) {
        if (policy.rpmLimit() <= 0) {
            return 0;
        }
        try {
            return redis.evalLong(RATE_SCRIPT,
                    List.of("rl:" + policy.keyId()),
                    List.of(Long.toString(clock.millis()),
                            Long.toString(RATE_WINDOW_MS),
                            Integer.toString(policy.rpmLimit()),
                            requestId));
        } catch (RedisUnavailableException e) {
            metrics.enforcementDegraded();
            log.log(LogLevel.WARN, "enforcement_degraded", e,
                    "keyId", policy.keyId(), "requestId", requestId);
            return 0;
        }
    }

    /** Reserves the estimate against one counter: the new total, or DENIED when the cap leaves no room. */
    private long reserve(String counterKey, long limitMicros, long ttlMs) {
        return redis.evalLong(BUDGET_CHECK_SCRIPT,
                List.of(counterKey),
                List.of(Long.toString(cfg.estimateMicros()),
                        Long.toString(limitMicros),
                        Long.toString(ttlMs)));
    }

    /**
     * One warn per capped tier at 80% or more of its limit (totals × 10 ≥
     * limit × 8): the operator's headroom before users start seeing
     * refusals. Unlimited tiers never alert.
     */
    private void softAlert(String tier, long id, long totalMicros, long limitMicros, String requestId) {
        if (limitMicros <= 0 || totalMicros * 10 < limitMicros * 8) {
            return;
        }
        metrics.budgetSoftAlert();
        log.warn("budget_soft_alert", "tier", tier, "id", id,
                "utilizationPercent", totalMicros * 100 / limitMicros, "requestId", requestId);
    }

    /** The key's own spend counter: one per key per UTC day. */
    private String dayCounterKey(KeyPolicy policy) {
        return "budget:" + policy.keyId() + ":" + DAY_STAMP.format(clock.instant());
    }

    /** The team's spend counter: one per team per UTC month. */
    private String monthCounterKey(KeyPolicy policy) {
        return "budget:team:" + policy.teamId() + ":" + MONTH_STAMP.format(clock.instant());
    }
}
