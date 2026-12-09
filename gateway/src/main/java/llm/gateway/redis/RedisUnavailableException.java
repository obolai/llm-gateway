package llm.gateway.redis;

/**
 * Redis was unreachable, too slow, or answered outside the integer/status
 * reply contract this client speaks. Carries the server's own message for
 * error replies, so logs show the reason Redis gave rather than a bare
 * "unavailable".
 */
public final class RedisUnavailableException extends RuntimeException {

    public RedisUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
