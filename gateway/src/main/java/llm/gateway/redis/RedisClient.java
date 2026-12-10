package llm.gateway.redis;

import java.util.List;

/**
 * The slice of Redis the gateway depends on: Lua scripts that answer with an
 * integer or with an array of them, plus a liveness probe. Implementations
 * throw {@link RedisUnavailableException} whenever Redis is unreachable, too
 * slow, or answers outside this contract.
 */
public interface RedisClient {

    /** Runs one Lua script; the reply must be an integer (`:`), else protocol error. */
    long evalLong(String script, List<String> keys, List<String> args);

    /** Runs one Lua script whose reply must be an array of integers (`*` of `:`), else protocol error. */
    List<Long> evalLongs(String script, List<String> keys, List<String> args);

    /** Liveness probe; `+PONG` expected. */
    void ping();
}
