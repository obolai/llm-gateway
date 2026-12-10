package llm.gateway.testsupport;

import llm.gateway.redis.RedisClient;
import llm.gateway.redis.RedisUnavailableException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A Redis that keeps its state. Counters and rate windows live in maps and
 * every script is answered from what those maps hold, so a test can ask what
 * a call actually wrote — the scripted fake can only say what it was told to
 * reply. The scripts are recognized by their header line and modelled as
 * their contract states; this is not a Lua interpreter, so a script whose
 * behaviour changes must be mirrored here or the fake stops being an oracle.
 */
public final class StatefulRedisClient implements RedisClient {

    /** One counter write a script made, in the order the scripts made them. */
    public record Write(String key, long delta) {
    }

    private static final String RATE_MARKER = "-- RATE.lua";
    private static final String CHECK_MARKER = "-- BUDGET_CHECK.lua";
    private static final String ADJUST_MARKER = "-- BUDGET_ADJUST.lua";

    private final Map<String, Long> counters = new LinkedHashMap<>();
    private final Map<String, Map<String, Long>> windows = new LinkedHashMap<>();
    private final Map<String, Long> ttls = new LinkedHashMap<>();
    private final Set<String> unreachableKeyPrefixes;
    private final List<FakeRedisClient.Call> calls = new ArrayList<>();
    private final List<Write> writes = new ArrayList<>();

    public StatefulRedisClient() {
        this(Set.of());
    }

    /** Prefixes whose keys are unreachable: a call naming one throws, as it would against a dead Redis. */
    public StatefulRedisClient(Set<String> unreachableKeyPrefixes) {
        this.unreachableKeyPrefixes = Set.copyOf(unreachableKeyPrefixes);
    }

    /** Puts a counter where a previous request would have left it. */
    public synchronized void seed(String counterKey, long micros) {
        counters.put(counterKey, micros);
    }

    /** Whether the key exists at all — a counter that was never written does not. */
    public synchronized boolean exists(String key) {
        return counters.containsKey(key) || windows.containsKey(key);
    }

    /** The counter's value, 0 when it does not exist. */
    public synchronized long counter(String key) {
        return counters.getOrDefault(key, 0L);
    }

    /** The ttl a script last set on the key, or -1 when it never set one. */
    public synchronized long ttl(String key) {
        return ttls.getOrDefault(key, -1L);
    }

    /** Every counter write, in order, unmodifiable. */
    public synchronized List<Write> writes() {
        return List.copyOf(writes);
    }

    /** Every recorded call, in order, unmodifiable. */
    public synchronized List<FakeRedisClient.Call> calls() {
        return List.copyOf(calls);
    }

    @Override
    public synchronized long evalLong(String script, List<String> keys, List<String> args) {
        record(script, keys, args);
        ensureReachable(keys);
        if (script.startsWith(CHECK_MARKER)) {
            Reply reply = reserve(keys, args);
            if (keys.size() != 1) {
                throw new IllegalStateException("a multi-counter reservation answers an array, not one integer");
            }
            return reply.code() != 0 ? reply.code() : reply.keyTotal();
        }
        if (script.startsWith(ADJUST_MARKER)) {
            return correct(keys, args);
        }
        if (script.startsWith(RATE_MARKER)) {
            return rate(keys.getFirst(), args);
        }
        throw new IllegalStateException("unknown script: " + firstLine(script));
    }

    @Override
    public synchronized List<Long> evalLongs(String script, List<String> keys, List<String> args) {
        record(script, keys, args);
        ensureReachable(keys);
        if (!script.startsWith(CHECK_MARKER)) {
            throw new IllegalStateException("script answers one integer: " + firstLine(script));
        }
        Reply reply = reserve(keys, args);
        return List.of(reply.code(), reply.keyTotal(), reply.teamTotal());
    }

    @Override
    public void ping() {
        // Nothing on the enforcement path pings; this fake only speaks EVAL.
    }

    /**
     * One reservation over the counters the call names: ARGV carries the
     * estimate, then one limit per key, then one ttl per key. A tier whose
     * limit is 0 is unlimited — never read, never written — and a tier that
     * would breach denies the whole call before anything is written. Every
     * read floors at zero, as the script's math.max does; the write does not.
     */
    private Reply reserve(List<String> keys, List<String> args) {
        int dimensions = keys.size();
        long estimate = Long.parseLong(args.get(0));
        long[] totals = new long[dimensions];
        for (int i = 0; i < dimensions; i++) {
            long limit = Long.parseLong(args.get(1 + i));
            if (limit <= 0) {
                continue;
            }
            long next = Math.max(0L, counters.getOrDefault(keys.get(i), 0L)) + estimate;
            if (next > limit) {
                return new Reply(-(i + 1L), 0, 0);
            }
            totals[i] = next;
        }
        for (int i = 0; i < dimensions; i++) {
            if (Long.parseLong(args.get(1 + i)) <= 0) {
                continue;
            }
            incr(keys.get(i), estimate);
            ttls.put(keys.get(i), Long.parseLong(args.get(1 + dimensions + i)));
        }
        return new Reply(0, totals[0], dimensions > 1 ? totals[1] : 0);
    }

    /** One correction over the counters the call names: ARGV carries the delta, then one ttl per key. */
    private long correct(List<String> keys, List<String> args) {
        long delta = Long.parseLong(args.get(0));
        for (int i = 0; i < keys.size(); i++) {
            incr(keys.get(i), delta);
            ttls.put(keys.get(i), Long.parseLong(args.get(1 + i)));
        }
        return 1;
    }

    /** The sliding window: prune what left it, count what is in it, add the request only when it fits. */
    private long rate(String key, List<String> args) {
        long now = Long.parseLong(args.get(0));
        long window = Long.parseLong(args.get(1));
        long rpm = Long.parseLong(args.get(2));
        Map<String, Long> members = new LinkedHashMap<>(windows.getOrDefault(key, Map.of()));
        members.values().removeIf(score -> score <= now - window);
        if (members.size() >= rpm) {
            long oldest = members.values().stream().mapToLong(Long::longValue).min().orElse(now);
            return Math.max(1, oldest + window - now);
        }
        members.put(args.get(3), now);
        windows.put(key, members);
        ttls.put(key, window + 10_000);
        return 0;
    }

    private void incr(String key, long delta) {
        counters.merge(key, delta, Long::sum);
        writes.add(new Write(key, delta));
    }

    private void record(String script, List<String> keys, List<String> args) {
        calls.add(new FakeRedisClient.Call(script, List.copyOf(keys), List.copyOf(args)));
    }

    private void ensureReachable(List<String> keys) {
        boolean unreachable = unreachableKeyPrefixes.stream()
                .anyMatch(prefix -> keys.stream().anyMatch(key -> key.startsWith(prefix)));
        if (unreachable) {
            throw new RedisUnavailableException("scripted unreachable: " + keys.getFirst(), null);
        }
    }

    private static String firstLine(String script) {
        int end = script.indexOf('\n');
        return end < 0 ? script : script.substring(0, end);
    }

    /** The reservation script's reply: a verdict code (0 allowed, negative denied) and the two totals. */
    private record Reply(long code, long keyTotal, long teamTotal) {
    }
}
