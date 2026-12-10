package llm.gateway.enforce;

import llm.contract.KeyPolicy;
import llm.gateway.Metrics;
import llm.gateway.redis.RedisClient;
import llm.gateway.redis.RedisUnavailableException;
import llm.log.Log;
import llm.log.LogLevel;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Admission-time rate and budget enforcement over Redis: one atomic Lua
 * script for the rate window, one for both budget dimensions, so a deny
 * never leaves partial state behind. The rate script counts a request only
 * when it admits it; the budget script judges the key's day and the team's
 * month together and returns before any write when either would breach, so
 * a refused request never shrinks anyone's remaining budget.
 *
 * <p>Dimensions are checked in a fixed order — requests-per-minute, then
 * both budgets — and a dimension whose limit is 0 is unlimited: it is not
 * asked at all. A key that is unlimited everywhere causes zero Redis calls.
 *
 * <p>An unreachable Redis fails the two kinds of dimension differently. The
 * rate limiter fails open (logged, counted, request continues to its
 * budgets): a lost limiter degrading to unlimited is an acceptable minute,
 * while a lost limiter blocking every request is an outage. A budget
 * counter fails closed into {@link EnforcementUnavailable}: spend that
 * cannot be checked must not be admitted.
 *
 * <p>After the response, {@link #adjust} corrects the counters the check
 * reserved by actual − estimate, against the instant the check stamped — a
 * request that straddles midnight corrects the day it reserved on. Its
 * failures are logged and counted, never thrown — the response is already
 * served, and a correction must not break anything behind it.
 *
 * <p>Every line this class writes goes through the injected service
 * logger, so its threshold follows the deployment's log level; the
 * check-path lines carry the request id, the adjust line rides without
 * one (it is emitted after the request it belongs to has ended).
 *
 * <p>The budget script names both counters at once, so enforcement needs a
 * single-instance Redis: on Redis Cluster the two keys hash to different
 * slots and every capped request fails closed with CROSSSLOT.
 */
public final class Enforcement {

    /** The window the rate script prunes by and every retry is measured against. */
    private static final long RATE_WINDOW_MS = 60_000L;

    /** A day counter must outlive the UTC day it names, however early in the day it was created. */
    private static final long DAY_COUNTER_TTL_MS = 144_000_000L;

    /** A month counter must outlive its UTC month (up to 31 days), however early it was created. */
    private static final long MONTH_COUNTER_TTL_MS = 3_456_000_000L;

    /** The budget script's allow reply; every other code is one it never writes. */
    private static final long ALLOWED = 0;

    /** The budget script's deny reply for the key's day; totals are always >= 0. */
    private static final long DENIED = -1;

    /** The budget script's deny reply for the team's month. */
    private static final long DENIED_TEAM = -2;

    /** The reservation reply's shape: a verdict code and the two totals. */
    private static final int RESERVATION_REPLY_SIZE = 3;

    /** The one cause an unavailable result names: stable text, never raw Redis output. */
    private static final String REDIS_UNAVAILABLE = "redis unavailable";

    /** Counter stamps come from the admission instant, pinned to UTC so caps reset at 00:00 UTC. */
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
     * Budget reservation over both dimensions at once: judged and written
     * inside one script, so a deny returns before any write and consumes
     * nothing on either counter. Both reads floor at zero: a counter an
     * earlier build drove negative is spent, not credit.
     */
    private static final String BUDGET_CHECK_SCRIPT = """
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

    /**
     * Post-response correction of the counters the check reserved, in one
     * script: a counter that was never reserved is never sent, so a
     * correction cannot create one.
     */
    private static final String BUDGET_ADJUST_SCRIPT = """
            -- BUDGET_ADJUST.lua   KEYS = the counters the check reserved  ARGV: delta_micros, one ttl_ms per key
            -- a tier that was never reserved is never sent here, so no correction can create its counter
            -- INCRBY takes ARGV[1] raw: a Lua number is formatted %.17g and a large one arrives in exponent form
            for i = 1, #KEYS do
              redis.call('INCRBY', KEYS[i], ARGV[1])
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
        Instant at = clock.instant();
        long retryAfterMs = admitByRate(policy, requestId, at);
        if (retryAfterMs > 0) {
            return new RateLimited(retryAfterMs);
        }
        long keyLimit = keyLimitMicros(policy);
        long teamLimit = teamLimitMicros(policy);
        if (keyLimit <= 0 && teamLimit <= 0) {
            return new Allowed(0, 0, 0, 0, at); // unlimited everywhere: Redis is never asked
        }
        List<Long> reply;
        try {
            reply = redis.evalLongs(BUDGET_CHECK_SCRIPT,
                    List.of(dayCounterKey(policy, at), monthCounterKey(policy, at)),
                    List.of(Long.toString(cfg.estimateMicros()), Long.toString(keyLimit),
                            Long.toString(teamLimit), Long.toString(DAY_COUNTER_TTL_MS),
                            Long.toString(MONTH_COUNTER_TTL_MS)));
        } catch (RedisUnavailableException e) {
            log.log(LogLevel.WARN, "enforcement_unavailable", e,
                    "keyId", policy.keyId(), "requestId", requestId);
            return new EnforcementUnavailable(REDIS_UNAVAILABLE);
        }
        return verdict(policy, reply, keyLimit, teamLimit, at, requestId);
    }

    /** Corrects the counters the check reserved by actual − estimate; never throws, whatever Redis answers. */
    public void adjust(KeyPolicy policy, Instant reservedAt, long actualMicros) {
        long deltaMicros = actualMicros - cfg.estimateMicros();
        List<String> keys = new ArrayList<>(2);
        List<String> args = new ArrayList<>(3);
        args.add(Long.toString(deltaMicros));
        if (keyLimitMicros(policy) > 0) {
            keys.add(dayCounterKey(policy, reservedAt));
            args.add(Long.toString(DAY_COUNTER_TTL_MS));
        }
        if (teamLimitMicros(policy) > 0) {
            keys.add(monthCounterKey(policy, reservedAt));
            args.add(Long.toString(MONTH_COUNTER_TTL_MS));
        }
        if (keys.isEmpty()) {
            return; // nothing was reserved, so there is nothing to correct
        }
        try {
            redis.evalLong(BUDGET_ADJUST_SCRIPT, keys, args);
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
    private long admitByRate(KeyPolicy policy, String requestId, Instant at) {
        if (policy.rpmLimit() <= 0) {
            return 0;
        }
        try {
            return redis.evalLong(RATE_SCRIPT,
                    List.of("rl:" + policy.keyId()),
                    List.of(Long.toString(at.toEpochMilli()),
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

    /** The reservation reply as a result: a deny consumed nothing, an allow carries both totals. */
    private EnforcementResult verdict(KeyPolicy policy, List<Long> reply, long keyLimit, long teamLimit,
                                      Instant at, String requestId) {
        if (reply.size() != RESERVATION_REPLY_SIZE) {
            return unavailable(policy, requestId, "replySize", reply.size());
        }
        long code = reply.get(0);
        if (code == DENIED) {
            return new BudgetExceeded("daily", keyLimit);
        }
        if (code == DENIED_TEAM) {
            return new BudgetExceeded("team-monthly", teamLimit);
        }
        if (code != ALLOWED) {
            // Any other code is one this script never writes, which is no
            // verdict at all: spend that could not be checked must not pass.
            return unavailable(policy, requestId, "replyCode", code);
        }
        long keyTotal = reply.get(1);
        long teamTotal = reply.get(2);
        softAlert("key", policy.keyId(), keyTotal, keyLimit, requestId);
        softAlert("team", policy.teamId(), teamTotal, teamLimit, requestId);
        return new Allowed(keyTotal, keyLimit, teamTotal, teamLimit, at);
    }

    /** A reply that carries no verdict: the same refusal a lost counter gets, with the shape of the reply on the line. */
    private EnforcementResult unavailable(KeyPolicy policy, String requestId, String field, long value) {
        log.warn("enforcement_unavailable", "keyId", policy.keyId(), "requestId", requestId,
                field, value);
        return new EnforcementUnavailable(REDIS_UNAVAILABLE);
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

    /** The key's own cap in micros; 0 means the tier is unlimited, so it is never reserved. */
    private static long keyLimitMicros(KeyPolicy policy) {
        return Money.centsToMicros(policy.dailyBudgetCents());
    }

    /** The team's cap in micros; 0 means the tier is unlimited, so it is never reserved. */
    private static long teamLimitMicros(KeyPolicy policy) {
        return Money.centsToMicros(policy.monthlyBudgetCents());
    }

    /** The key's own spend counter: one per key per UTC day of the admission. */
    private static String dayCounterKey(KeyPolicy policy, Instant at) {
        return "budget:" + policy.keyId() + ":" + DAY_STAMP.format(at);
    }

    /** The team's spend counter: one per team per UTC month of the admission. */
    private static String monthCounterKey(KeyPolicy policy, Instant at) {
        return "budget:team:" + policy.teamId() + ":" + MONTH_STAMP.format(at);
    }
}
