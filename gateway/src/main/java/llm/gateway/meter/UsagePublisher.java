package llm.gateway.meter;

import llm.contract.UsageEvent;
import llm.gateway.Metrics;
import llm.gateway.redis.BoundedRedisClient;
import llm.gateway.redis.RedisUnavailableException;
import llm.log.Log;
import llm.log.LogLevel;

import java.time.Duration;
import java.util.List;
import java.util.function.Function;

/**
 * The gateway's usage-event sink: every metered request's event is appended
 * to the Redis stream the ledger consumes, bounded so a stopped consumer
 * costs stream depth rather than Redis memory. The script's last expression
 * is an integer because the client behind it parses no bulk strings — the
 * reply XADD itself produces is one.
 *
 * <p>A publish that fails — Redis throwing, or the shared pool lending no
 * connection within the bounded wait — is the one failure this sink
 * swallows: the answer is already with the client, and telemetry must not
 * take the request down with it. A dropped event is a lost record, counted
 * and named on one warn line carrying its request id; no second copy of it
 * exists anywhere, so the ledger row simply never lands. Anything else, a
 * serializer that throws included, propagates to the request path exactly
 * as metering failures always have.
 */
public final class UsagePublisher {

    /** The stream the ledger's consumer drains. */
    private static final String STREAM = "usage:events";

    private static final String PUBLISH_SCRIPT = """
            -- KEYS[1]=usage:events  ARGV[1]=event JSON
            redis.call('XADD', KEYS[1], 'MAXLEN', '~', '100000', '*', 'event', ARGV[1])
            return 1
            """;

    private final BoundedRedisClient redis;
    private final Duration publishAcquireTimeout;
    private final Function<UsageEvent, String> serializer;
    private final Metrics metrics;
    private final Log log;

    public UsagePublisher(BoundedRedisClient redis, Duration publishAcquireTimeout,
                          Function<UsageEvent, String> serializer, Metrics metrics, Log log) {
        this.redis = redis;
        this.publishAcquireTimeout = publishAcquireTimeout;
        this.serializer = serializer;
        this.metrics = metrics;
        this.log = log;
    }

    /**
     * Appends one event to the ledger stream, dropping it — counted, warned —
     * when Redis cannot be reached or lends no connection within the bounded
     * wait.
     */
    public void publish(UsageEvent event) {
        // Deliberately outside the swallow: serialization is not publishing,
        // and an event that cannot be serialized must surface, not vanish.
        String json = serializer.apply(event);
        try {
            redis.tryEvalLong(PUBLISH_SCRIPT, List.of(STREAM), List.of(json), publishAcquireTimeout);
        } catch (RedisUnavailableException e) {
            metrics.usageEventDropped();
            log.log(LogLevel.WARN, "usage_event_unpublished", e, "requestId", event.requestId());
        }
    }
}
