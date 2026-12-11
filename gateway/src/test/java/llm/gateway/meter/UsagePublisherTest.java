package llm.gateway.meter;

import com.fasterxml.jackson.databind.JsonNode;
import llm.contract.UsageEvent;
import llm.contract.UsageJson;
import llm.gateway.Metrics;
import llm.gateway.testsupport.FakeRedisClient;
import llm.gateway.testsupport.LogCapture;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The sink every metered request's event goes through on its way to the
 * ledger's stream. The append is pinned byte for byte — a consumer rebuilt
 * against this pin must accept what the gateway ships — and its failure
 * handling is scoped exactly: an unreachable Redis, or a pool that cannot
 * lend a connection within the publish's bounded wait, costs one counted
 * warn and never the request, while a serializer that throws or a Redis
 * answering outside the contract still propagates.
 */
class UsagePublisherTest {

    /**
     * Built from escaped lines, not a shared constant: the pin has to fail on
     * any edit to what ships, including the comment and the trailing newline.
     */
    private static final String PUBLISH_SCRIPT = "-- KEYS[1]=usage:events  ARGV[1]=event JSON\n"
            + "redis.call('XADD', KEYS[1], 'MAXLEN', '~', '100000', '*', 'event', ARGV[1])\n"
            + "return 1\n";

    /** The wired bound: the process default, and the value every pin here borrows with. */
    private static final Duration ACQUIRE_TIMEOUT = Duration.ofMillis(100);

    @Test
    void appendsTheSerializedEventWithTheBoundedStreamScript() {
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());
        Metrics metrics = new Metrics();
        UsagePublisher publisher = new UsagePublisher(redis, ACQUIRE_TIMEOUT,
                UsageJson::serialize, metrics, LogCapture.silent());

        UsageEvent event = event();
        publisher.publish(event);

        FakeRedisClient.Call publish = redis.calls().getFirst();
        assertEquals(PUBLISH_SCRIPT, publish.script(), "the script ships verbatim, comment and cap included");
        assertEquals(List.of("usage:events"), publish.keys());
        assertEquals(1, publish.args().size());
        assertEquals(UsageJson.serialize(event), publish.args().getFirst());
        assertFalse(dropped(metrics), () -> "a published event drops nothing: " + metrics.render());
    }

    @Test
    void thePublishBorrowsItsConnectionThroughTheBoundedWait() {
        // The publish shares the enforcement pool, and a black-holed Redis
        // must not let it queue behind the borrowers holding that pool: the
        // append goes out as a bounded borrow carrying the wired timeout, so
        // exhaustion costs one counted drop instead of a held request.
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());
        Metrics metrics = new Metrics();
        UsagePublisher publisher = new UsagePublisher(redis, ACQUIRE_TIMEOUT,
                UsageJson::serialize, metrics, LogCapture.silent());

        publisher.publish(event());

        assertEquals(List.of(ACQUIRE_TIMEOUT), redis.tryTimeouts(),
                "the publish's pool wait is the configured bound, never the blocking borrow");
    }

    @Test
    void anExhaustedPoolDropsTheEventExactlyLikeAnUnreachableRedis() {
        // Exhaustion is not told apart from any other way the publish failed:
        // one warn, one counter, no exception, and no script reached Redis —
        // the borrow itself is what gave up.
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());
        redis.exhaustPool();
        Metrics metrics = new Metrics();
        LogCapture logs = new LogCapture();
        UsagePublisher publisher = new UsagePublisher(redis, ACQUIRE_TIMEOUT,
                UsageJson::serialize, metrics, logs.log());

        assertDoesNotThrow(() -> publisher.publish(event()));

        assertTrue(metrics.render().contains("gateway_usage_events_dropped_total 1"),
                () -> "the dropped event must be counted: " + metrics.render());
        JsonNode warn = logs.await("usage_event_unpublished");
        assertEquals("req-1", warn.path("requestId").asText(),
                () -> "the warn names the request whose event was dropped: " + warn);
        assertEquals(List.of(ACQUIRE_TIMEOUT), redis.tryTimeouts(), "the bounded borrow was attempted");
        assertTrue(redis.calls().isEmpty(), "no script is sent from a borrow that never got a connection");
    }

    @Test
    void anUnreachableRedisDropsTheEventWithOneWarnAndNeverThrows() {
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of("usage:events"));
        Metrics metrics = new Metrics();
        LogCapture logs = new LogCapture();
        UsagePublisher publisher = new UsagePublisher(redis, ACQUIRE_TIMEOUT,
                UsageJson::serialize, metrics, logs.log());

        assertDoesNotThrow(() -> publisher.publish(event()));

        assertTrue(metrics.render().contains("gateway_usage_events_dropped_total 1"),
                () -> "the lost event must be counted: " + metrics.render());
        JsonNode warn = logs.await("usage_event_unpublished");
        assertEquals("req-1", warn.path("requestId").asText(),
                () -> "the warn names the request whose event was lost: " + warn);
        assertEquals(1, redis.calls().size(), "the publish was attempted, not skipped");
    }

    @Test
    void anAnswerOutsideTheRedisContractStillPropagates() {
        // The swallow is typed, not blanket: a reply this client cannot parse
        // is a metering failure like any other, and it must stay one.
        FakeRedisClient redis = new FakeRedisClient(List.of(), Set.of());
        Metrics metrics = new Metrics();
        UsagePublisher publisher = new UsagePublisher(redis, ACQUIRE_TIMEOUT,
                UsageJson::serialize, metrics, LogCapture.silent());

        assertThrows(IllegalStateException.class, () -> publisher.publish(event()));
        assertFalse(dropped(metrics), () -> "only a lost append counts as dropped: " + metrics.render());
    }

    @Test
    void aThrowingSerializerPropagatesBeforeRedisIsAsked() {
        // Serialization is not publishing: the swallow covers the append
        // alone, so an event that cannot be serialized surfaces on the
        // request path instead of vanishing into a counted warn.
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());
        Metrics metrics = new Metrics();
        UsagePublisher publisher = new UsagePublisher(redis, ACQUIRE_TIMEOUT, event -> {
            throw new IllegalStateException("serializer down");
        }, metrics, LogCapture.silent());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> publisher.publish(event()));

        assertEquals("serializer down", thrown.getMessage());
        assertTrue(redis.calls().isEmpty(), "nothing is appended from an event that could not be serialized");
        assertFalse(dropped(metrics), () -> "a serialization failure is not a dropped event: " + metrics.render());
    }

    private static boolean dropped(Metrics metrics) {
        return metrics.render().lines().anyMatch(line -> line.startsWith("gateway_usage_events_dropped_total"));
    }

    private static UsageEvent event() {
        return new UsageEvent("9", "session_1", "glm-5.3", "glm-5.3", "glm",
                33, 12, 10, 100, 4, 120, 200, "home",
                Instant.parse("2026-12-11T10:00:00Z"), 1L, 234L, "test", "req-1");
    }
}
