package llm.gateway.testsupport;

import llm.gateway.redis.BoundedRedisClient;
import llm.gateway.redis.RedisUnavailableException;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A Redis client for pinning what the gateway sends: every script call is
 * recorded verbatim, replies come off a fixed queue — one of integers, one of
 * integer arrays — and any call whose first-matching key starts with an
 * "unreachable" prefix throws instead, so a test can take Redis down for one
 * dimension (say, the rate limiter) while the budgets stay reachable. A call
 * that throws consumes no reply, keeping the scripted sequence aligned with
 * the calls that succeed. The bounded borrow is scripted separately: a pool
 * marked exhausted fails it before any script is sent.
 */
public final class FakeRedisClient implements BoundedRedisClient {

    /** One script invocation exactly as the gateway issued it. */
    public record Call(String script, List<String> keys, List<String> args) {
    }

    private final Queue<Long> replies;
    private final Queue<List<Long>> arrayReplies;
    private final Set<String> unreachableKeyPrefixes;
    private final List<Call> calls = new ArrayList<>();
    private final List<Duration> tryTimeouts = new CopyOnWriteArrayList<>();
    private volatile int unreachableFromCall = 1;
    private volatile int stallFromCall = Integer.MAX_VALUE;
    private volatile long stallMs;
    private volatile boolean poolExhausted;

    public FakeRedisClient(List<Long> replies, Set<String> unreachableKeyPrefixes) {
        this(replies, List.of(), unreachableKeyPrefixes);
    }

    public FakeRedisClient(List<Long> replies, List<List<Long>> arrayReplies,
                           Set<String> unreachableKeyPrefixes) {
        this.replies = new ArrayDeque<>(replies);
        this.arrayReplies = new ArrayDeque<>(arrayReplies);
        this.unreachableKeyPrefixes = Set.copyOf(unreachableKeyPrefixes);
    }

    /** Every recorded call, in order, unmodifiable. */
    public List<Call> calls() {
        return List.copyOf(calls);
    }

    /** The acquire timeout of every bounded borrow, in order, unmodifiable. */
    public List<Duration> tryTimeouts() {
        return List.copyOf(tryTimeouts);
    }

    /** Makes every bounded borrow fail as an exhausted pool: the wait ends without a connection to lend. */
    public void exhaustPool() {
        this.poolExhausted = true;
    }

    /** Starts the outage at the nth call (1-based): a check can pass and the correction behind it fail. */
    public void unreachableFrom(int nthCall) {
        this.unreachableFromCall = nthCall;
    }

    /**
     * Starts a stall at the nth call (1-based): from there the reply takes
     * this long, as a saturated pool or a slow read does. Nothing stalls
     * until a test asks for it.
     */
    public void stallFrom(int nthCall, long millis) {
        this.stallFromCall = nthCall;
        this.stallMs = millis;
    }

    @Override
    public long tryEvalLong(String script, List<String> keys, List<String> args, Duration acquireTimeout) {
        tryTimeouts.add(acquireTimeout);
        if (poolExhausted) {
            throw new RedisUnavailableException(
                    "no pooled redis connection free within " + acquireTimeout.toMillis() + " ms", null);
        }
        return evalLong(script, keys, args);
    }

    @Override
    public long evalLong(String script, List<String> keys, List<String> args) {
        record(script, keys, args);
        stall();
        ensureReachable(keys);
        if (replies.isEmpty()) {
            throw new IllegalStateException("no scripted reply left for key " + keys.getFirst());
        }
        return replies.remove();
    }

    @Override
    public List<Long> evalLongs(String script, List<String> keys, List<String> args) {
        record(script, keys, args);
        stall();
        ensureReachable(keys);
        if (arrayReplies.isEmpty()) {
            throw new IllegalStateException("no scripted array reply left for key " + keys.getFirst());
        }
        return arrayReplies.remove();
    }

    @Override
    public void ping() {
        // Nothing on the enforcement path pings; this fake only speaks EVAL.
    }

    private void record(String script, List<String> keys, List<String> args) {
        calls.add(new Call(script, List.copyOf(keys), List.copyOf(args)));
    }

    private void stall() {
        if (calls.size() < stallFromCall) {
            return;
        }
        try {
            Thread.sleep(stallMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while stalling", e);
        }
    }

    private void ensureReachable(List<String> keys) {
        if (calls.size() < unreachableFromCall) {
            return;
        }
        boolean unreachable = unreachableKeyPrefixes.stream()
                .anyMatch(prefix -> keys.stream().anyMatch(key -> key.startsWith(prefix)));
        if (unreachable) {
            throw new RedisUnavailableException("scripted unreachable: " + keys.getFirst(), null);
        }
    }
}
