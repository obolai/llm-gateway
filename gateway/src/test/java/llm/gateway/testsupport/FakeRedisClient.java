package llm.gateway.testsupport;

import llm.gateway.redis.RedisClient;
import llm.gateway.redis.RedisUnavailableException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;

/**
 * A Redis client for pinning what the gateway sends: every script call is
 * recorded verbatim, replies come off a fixed queue, and any call whose
 * first-matching key starts with an "unreachable" prefix throws instead —
 * so a test can take Redis down for one dimension (say, the rate limiter)
 * while the budgets stay reachable. A call that throws consumes no reply,
 * keeping the scripted sequence aligned with the calls that succeed.
 */
public final class FakeRedisClient implements RedisClient {

    /** One script invocation exactly as the gateway issued it. */
    public record Call(String script, List<String> keys, List<String> args) {
    }

    private final Queue<Long> replies;
    private final Set<String> unreachableKeyPrefixes;
    private final List<Call> calls = new ArrayList<>();

    public FakeRedisClient(List<Long> replies, Set<String> unreachableKeyPrefixes) {
        this.replies = new ArrayDeque<>(replies);
        this.unreachableKeyPrefixes = Set.copyOf(unreachableKeyPrefixes);
    }

    /** Every recorded call, in order, unmodifiable. */
    public List<Call> calls() {
        return List.copyOf(calls);
    }

    @Override
    public long evalLong(String script, List<String> keys, List<String> args) {
        calls.add(new Call(script, List.copyOf(keys), List.copyOf(args)));
        if (unreachableKeyPrefixes.stream().anyMatch(prefix ->
                keys.stream().anyMatch(key -> key.startsWith(prefix)))) {
            throw new RedisUnavailableException("scripted unreachable: " + keys.get(0), null);
        }
        if (replies.isEmpty()) {
            throw new IllegalStateException("no scripted reply left for key " + keys.get(0));
        }
        return replies.remove();
    }

    @Override
    public void ping() {
        // Nothing on the enforcement path pings; this fake only speaks EVAL.
    }
}
