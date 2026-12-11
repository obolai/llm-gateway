package llm.gateway.meter;

import com.fasterxml.jackson.databind.JsonNode;
import llm.contract.UsageEvent;
import llm.contract.UsageJson;
import llm.gateway.Metrics;
import llm.gateway.testsupport.FakeRedisClient;
import llm.gateway.testsupport.LogCapture;
import org.junit.jupiter.api.Test;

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
 * handling is scoped exactly: an unreachable Redis costs one counted warn and
 * never the request, while a serializer that throws or a Redis answering
 * outside the contract still propagates.
 */
class UsagePublisherTest {

    /**
     * Built from escaped lines, not a shared constant: the pin has to fail on
     * any edit to what ships, including the comment and the trailing newline.
     */
    private static final String PUBLISH_SCRIPT = "-- KEYS[1]=usage:events  ARGV[1]=event JSON\n"
            + "redis.call('XADD', KEYS[1], 'MAXLEN', '~', '100000', '*', 'event', ARGV[1])\n"
            + "return 1\n";

    @Test
    void appendsTheSerializedEventWithTheBoundedStreamScript() {
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of());
        Metrics metrics = new Metrics();
        UsagePublisher publisher = new UsagePublisher(redis, UsageJson::serialize, metrics, LogCapture.silent());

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
    void anUnreachableRedisDropsTheEventWithOneWarnAndNeverThrows() {
        FakeRedisClient redis = new FakeRedisClient(List.of(1L), Set.of("usage:events"));
        Metrics metrics = new Metrics();
        LogCapture logs = new LogCapture();
        UsagePublisher publisher = new UsagePublisher(redis, UsageJson::serialize, metrics, logs.log());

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
        UsagePublisher publisher = new UsagePublisher(redis, UsageJson::serialize, metrics, LogCapture.silent());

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
        UsagePublisher publisher = new UsagePublisher(redis, event -> {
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
