package llm.gateway.redis;

import java.time.Duration;
import java.util.List;

/**
 * A {@link RedisClient} whose script channel can also give up on the pool:
 * one EVAL that waits at most the given timeout for a connection to lend and
 * reports an exhausted pool as {@link RedisUnavailableException} — the same
 * failure as an unreachable Redis, so a caller whose work is droppable can
 * drop it instead of queueing behind the borrowers holding the pool.
 */
public interface BoundedRedisClient extends RedisClient {

    /**
     * Runs one Lua script as {@link #evalLong(String, List, List)}, except the
     * wait for a pooled connection is bounded: when none is free within the
     * timeout the call fails as unavailability instead of queueing. A zero
     * timeout is one immediate attempt; a negative one is a caller error.
     */
    long tryEvalLong(String script, List<String> keys, List<String> args, Duration acquireTimeout);
}
