package llm.control.meter;

import com.fasterxml.jackson.databind.JsonNode;
import llm.contract.UsageEvent;
import llm.contract.UsageJson;
import llm.control.LogCapture;
import llm.control.db.Database;
import llm.control.db.Migrations;
import llm.control.db.TestPg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ledger consumer's contract, against a real redis:7 and the shared test
 * Postgres — no fakes, because the pins are exactly the behaviours (pending
 * lists, group idempotency, conflict handling) that a fake would re-implement
 * wrongly. Every test drives the loop one entry at a time through stepOnce,
 * so "the loop read it but never acked" is a state the test builds with the
 * consumer's own read, not a mock.
 */
class UsageConsumerTest {

    private static final String STREAM = "usage:events";

    /** The prefix every seeded request id carries; the cleanup deletes by it. */
    private static final String ID_PREFIX = "req-meter-";

    private final LogCapture logs = new LogCapture();

    @BeforeAll
    static void schema() {
        new Migrations(TestPg.database()).run();
    }

    @AfterEach
    void noLedgerRowsOrStreamStateSurviveATest() {
        // Postgres rows first and always: the admin suite asserts an empty
        // ledger, and leftover rows break it no matter which class runs first.
        TestPg.database().withConnection(conn -> conn.createStatement()
                .executeUpdate("DELETE FROM usage_events WHERE request_id LIKE '" + ID_PREFIX + "%'"));
        try (StreamRedisReader reader = TestRedis.reader()) {
            // Deleting the stream takes the group and its pending list with
            // it; the next test recreates both through the consumer.
            reader.evalLong("return redis.call('DEL', KEYS[1])", List.of(STREAM), List.of());
        } catch (Exception e) {
            // The restart test can leave the container stopped when it fails;
            // whichever test runs next rebuilds what it needs anyway.
        }
    }

    @Test
    void groupCreationIsIdempotentAndConsumesABacklogLeftBeforeIt() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            // The backlog exists before any group does, as after a full Redis
            // rebuild: the group is created at id 0 and must read it.
            String id = requestId();
            xadd(reader, UsageJson.serialize(event(id, 5L, 15)));

            UsageConsumer consumer = new UsageConsumer(TestPg.database(), reader, logs.log());
            consumer.ensureGroup();
            consumer.ensureGroup();

            assertTrue(consumer.stepOnce(), "the pre-existing backlog entry is delivered");
            assertNotNull(ledgerRow(id));
            assertFalse(consumer.stepOnce(), "the entry is gone after one delivery");
            assertEquals(1, ledgerCount(id));
        }
    }

    @Test
    void writesTheLedgerRowFieldForFieldIncludingNulls() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            UsageConsumer consumer = new UsageConsumer(TestPg.database(), reader, logs.log());
            consumer.ensureGroup();

            String unpriced = requestId();
            xadd(reader, UsageJson.serialize(event(unpriced, null, -1)));
            assertTrue(consumer.stepOnce());

            Map<String, Object> row = ledgerRow(unpriced);
            assertNotNull(row);
            assertEquals(42L, row.get("key_id"));
            assertEquals(7L, row.get("team_id"));
            assertEquals("sess-1", row.get("session_id"));
            assertEquals("logical-x", row.get("logical_model"));
            assertEquals("provider-x", row.get("provider_model"));
            assertEquals("glm", row.get("provider"));
            assertEquals(101L, row.get("input_tokens"));
            assertEquals(202L, row.get("output_tokens"));
            assertEquals(303L, row.get("cache_creation_input_tokens"));
            assertEquals(404L, row.get("cache_read_input_tokens"));
            assertNull(row.get("cost_micros"), "an unpriced event writes NULL, never an invented number");
            assertEquals("book-1", row.get("price_book_version"));
            assertNull(row.get("ttft_ms"), "no first byte ever arrived");
            assertEquals(555L, row.get("latency_ms"));
            assertEquals(200, row.get("status"));
            assertEquals("route-why", row.get("route_reason"));
            assertEquals(Instant.parse("2026-12-11T08:09:10.125Z"), row.get("ts"));

            String priced = requestId();
            xadd(reader, UsageJson.serialize(event(priced, 987654L, 15)));
            assertTrue(consumer.stepOnce());
            Map<String, Object> pricedRow = ledgerRow(priced);
            assertEquals(987654L, pricedRow.get("cost_micros"));
            assertEquals(15L, pricedRow.get("ttft_ms"));
        }
    }

    @Test
    void theSameRequestDeliveredTwiceLandsAsOneRowAndOneCost() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            UsageConsumer consumer = new UsageConsumer(TestPg.database(), reader, logs.log());
            consumer.ensureGroup();
            String id = requestId();
            String body = UsageJson.serialize(event(id, 500L, 15));
            xadd(reader, body);
            xadd(reader, body);

            assertTrue(consumer.stepOnce());
            assertTrue(consumer.stepOnce());

            assertEquals(1, ledgerCount(id), "a redelivered event must not double-count");
            assertEquals(500L, ledgerRow(id).get("cost_micros"));
        }
    }

    @Test
    void anEntryUnackedWhenTheLoopDiedIsRedeliveredToTheNextOne() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            String id = requestId();
            xadd(reader, UsageJson.serialize(event(id, 5L, 15)));

            // The dead loop's read: the entry sits in this consumer name's
            // pending list, delivered but never acked.
            UsageConsumer dead = new UsageConsumer(TestPg.database(), reader, logs.log());
            dead.ensureGroup();
            List<String> delivered = dead.readOne(">");
            assertEquals(3, delivered.size());
            assertTrue(delivered.get(2).contains(id), () -> "wrong entry read: " + delivered);

            // The restarted loop: a fresh reader and consumer instance, whose
            // first move is draining its own pending list.
            try (StreamRedisReader fresh = TestRedis.reader()) {
                UsageConsumer restarted = new UsageConsumer(TestPg.database(), fresh, logs.log());
                restarted.ensureGroup();
                assertTrue(restarted.stepOnce(), "the unacked entry is redelivered from pending");
                assertEquals(1, ledgerCount(id));
                assertEquals(5L, ledgerRow(id).get("cost_micros"));
                assertFalse(restarted.stepOnce(), "the recovered entry is acked, not relooped forever");
            }
        }
    }

    @Test
    void anEntryDeletedWhilePendingIsWarnedLostAndTheLoopMovesOn() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            UsageConsumer consumer = new UsageConsumer(TestPg.database(), reader, logs.log());
            consumer.ensureGroup();
            String lost = requestId();
            String deletedId = xadd(reader, UsageJson.serialize(event(lost, 5L, 15)));
            String next = requestId();
            xadd(reader, UsageJson.serialize(event(next, 6L, 16)));

            // Deliver the first entry, then delete it out from under the
            // pending list — the stream-trim outcome without the volume.
            assertEquals(deletedId, consumer.readOne(">").get(0));
            reader.evalLong("return redis.call('XDEL', KEYS[1], ARGV[1])",
                    List.of(STREAM), List.of(deletedId));

            assertTrue(consumer.stepOnce(), "the drained entry is handled, not skipped silently");
            JsonNode warn = logs.await("usage_event_lost");
            assertEquals(deletedId, warn.path("id").asText());
            assertNull(ledgerRow(lost), "a lost entry writes no row");

            assertTrue(consumer.stepOnce(), "the entry behind the lost one is still processed");
            assertEquals(6L, ledgerRow(next).get("cost_micros"));
            assertFalse(consumer.stepOnce());
        }
    }

    @Test
    void aMalformedEntryIsWarnedDroppedAndDoesNotBlockTheOneBehindIt() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            UsageConsumer consumer = new UsageConsumer(TestPg.database(), reader, logs.log());
            consumer.ensureGroup();
            String garbageId = xadd(reader, "this is not an event");
            String wrongFieldId = xaddField(reader, "not-event", "{}");
            String good = requestId();
            xadd(reader, UsageJson.serialize(event(good, 5L, 15)));

            assertTrue(consumer.stepOnce());
            JsonNode dropped = logs.await("usage_event_dropped");
            assertEquals(garbageId, dropped.path("id").asText());

            assertTrue(consumer.stepOnce());
            JsonNode lost = logs.await("usage_event_lost");
            assertEquals(wrongFieldId, lost.path("id").asText());

            assertTrue(consumer.stepOnce());
            assertEquals(5L, ledgerRow(good).get("cost_micros"));
            assertEquals(1, ledgerPrefixCount(), "only the well-formed entry wrote a row");
        }
    }

    @Test
    void aNulBearingSessionIdIsDroppedAckedAndTheEntryBehindItLands() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            UsageConsumer consumer = new UsageConsumer(TestPg.database(), reader, logs.log());
            consumer.ensureGroup();
            // The gateway nulls its own NUL-bearing ids, so this entry is
            // crafted raw — the pin guards against any producer that skips that.
            String poison = requestId();
            String poisonEntry = xadd(reader, UsageJson.serialize(
                    eventWith(poison, "a\u0000b", Instant.parse("2026-12-11T08:09:10.125Z"), 5L)));
            String behind = requestId();
            xadd(reader, UsageJson.serialize(event(behind, 6L, 16)));

            assertTrue(consumer.stepOnce(), "the refused entry is handled, not skipped");
            JsonNode dropped = logs.await("usage_event_dropped");
            assertEquals(poisonEntry, dropped.path("id").asText());
            assertEquals("22021", dropped.path("sqlstate").asText());
            // The line carries the id and the SQLSTATE and nothing else: an
            // attached exception would quote the failing row's bytes.
            Set<String> fields = new HashSet<>();
            Iterator<String> names = dropped.fieldNames();
            while (names.hasNext()) {
                fields.add(names.next());
            }
            assertEquals(Set.of("time", "level", "service", "event", "id", "sqlstate"), fields,
                    () -> "the drop line carries id and SQLSTATE only: " + dropped);

            assertNull(ledgerRow(poison), "a row the database refuses deterministically writes nothing");
            assertTrue(consumer.stepOnce(), "the entry behind the refused one is acked past, still processed");
            assertEquals(6L, ledgerRow(behind).get("cost_micros"));
            assertFalse(consumer.stepOnce());
        }
    }

    @Test
    void anOutOfRangeTimestampIsDroppedLikeAnyDeterministicRefusal() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            UsageConsumer consumer = new UsageConsumer(TestPg.database(), reader, logs.log());
            consumer.ensureGroup();
            // Year 294277 overflows timestamptz on insert (SQLSTATE class 22)
            // while parsing fine — the signed form is what java.time accepts.
            String far = requestId();
            xadd(reader, UsageJson.serialize(
                    eventWith(far, "sess-1", Instant.parse("+294277-01-01T00:00:00Z"), 5L)));
            String behind = requestId();
            xadd(reader, UsageJson.serialize(event(behind, 6L, 16)));

            assertTrue(consumer.stepOnce());
            JsonNode dropped = logs.await("usage_event_dropped");
            assertEquals("22008", dropped.path("sqlstate").asText(),
                    () -> "an out-of-range timestamp is a data exception: " + dropped);

            assertNull(ledgerRow(far));
            assertTrue(consumer.stepOnce(), "the entry behind the refused one is acked past, still processed");
            assertEquals(6L, ledgerRow(behind).get("cost_micros"));
            assertFalse(consumer.stepOnce());
        }
    }

    @Test
    void anInsertFailureLeavesTheEntryPendingAndRetriesItNextLoop() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            String id = requestId();
            xadd(reader, UsageJson.serialize(event(id, 5L, 15)));
            // A Postgres nothing can reach: refused on a port no server holds.
            Database dead = new Database("jdbc:postgresql://127.0.0.1:1/llm", "postgres", "postgres");
            UsageConsumer consumer = new UsageConsumer(dead, reader, logs.log());
            consumer.ensureGroup();

            assertTrue(consumer.stepOnce(), "the entry was read and handled, just not written");
            logs.await("usage_event_deferred");
            assertEquals(0, ledgerCount(id), "nothing was written to the dead database");

            UsageConsumer revived = new UsageConsumer(TestPg.database(), reader, logs.log());
            assertTrue(revived.stepOnce(), "the still-pending entry is re-read on the next loop");
            assertEquals(1, ledgerCount(id));
            assertEquals(5L, ledgerRow(id).get("cost_micros"));
        }
    }

    @Test
    void theLoopSurvivesARedisRestart() throws Exception {
        LogCapture loopLogs = new LogCapture();
        UsageConsumer consumer = new UsageConsumer(TestPg.database(), TestRedis.reader(), loopLogs.log());
        Thread loop = Thread.ofVirtual().start(consumer::run);
        try {
            try (StreamRedisReader reader = TestRedis.reader()) {
                String before = requestId();
                xadd(reader, UsageJson.serialize(event(before, 5L, 15)));
                assertNotNull(awaitRow(before), "the loop consumes before the restart");
            }

            TestRedis.REDIS.stop();
            loopLogs.awaitCount("usage_stream_unreadable", 1);
            assertTrue(loop.isAlive(), "a dead Redis must not kill the loop");

            TestRedis.REDIS.start();
            String after = requestId();
            try (StreamRedisReader reader = TestRedis.reader()) {
                xadd(reader, UsageJson.serialize(event(after, 6L, 16)));
            }
            Map<String, Object> row = awaitRow(after);
            assertNotNull(row, () -> "the loop recovers once Redis is back; alive=" + loop.isAlive()
                    + "; its lines: " + loopLogs.raw());
            assertTrue(loop.isAlive());
        } finally {
            loop.interrupt();
            loop.join(10_000);
            assertFalse(loop.isAlive(), "an interrupt stops the loop");
            restartRedisForTheNextTest();
        }
    }

    /** A unique request id under the prefix the cleanup deletes. */
    private static String requestId() {
        return ID_PREFIX + System.nanoTime();
    }

    private static UsageEvent event(String requestId, Long costMicros, long ttftMs) {
        return new UsageEvent("42", "sess-1", "logical-x", "provider-x", "glm",
                101, 202, 303, 404, ttftMs, 555, 200, "route-why",
                Instant.parse("2026-12-11T08:09:10.125Z"), 7, costMicros, "book-1", requestId);
    }

    /** The variant the refused-row pins need: a session id and ts of the test's choosing. */
    private static UsageEvent eventWith(String requestId, String sessionId, Instant ts, Long costMicros) {
        return new UsageEvent("42", sessionId, "logical-x", "provider-x", "glm",
                101, 202, 303, 404, 15, 555, 200, "route-why", ts, 7, costMicros, "book-1", requestId);
    }

    /** Appends one event body to the stream and returns its stream id. */
    private static String xadd(StreamRedisReader reader, String body) throws IOException {
        return xaddField(reader, "event", body);
    }

    private static String xaddField(StreamRedisReader reader, String field, String value)
            throws IOException {
        return reader.evalStrings(
                "local id = redis.call('XADD', KEYS[1], '*', ARGV[1], ARGV[2]) return {id}",
                List.of(STREAM), List.of(field, value)).get(0);
    }

    private static Map<String, Object> ledgerRow(String requestId) {
        return TestPg.database().withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT key_id, team_id, session_id, logical_model, provider_model, provider, "
                            + "input_tokens, output_tokens, cache_creation_input_tokens, cache_read_input_tokens, "
                            + "cost_micros, price_book_version, ttft_ms, latency_ms, status, route_reason, ts "
                            + "FROM usage_events WHERE request_id = ?")) {
                ps.setString(1, requestId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("key_id", rs.getLong("key_id"));
                    row.put("team_id", rs.getLong("team_id"));
                    row.put("session_id", rs.getString("session_id"));
                    row.put("logical_model", rs.getString("logical_model"));
                    row.put("provider_model", rs.getString("provider_model"));
                    row.put("provider", rs.getString("provider"));
                    row.put("input_tokens", rs.getLong("input_tokens"));
                    row.put("output_tokens", rs.getLong("output_tokens"));
                    row.put("cache_creation_input_tokens", rs.getLong("cache_creation_input_tokens"));
                    row.put("cache_read_input_tokens", rs.getLong("cache_read_input_tokens"));
                    row.put("cost_micros", rs.getObject("cost_micros"));
                    row.put("price_book_version", rs.getString("price_book_version"));
                    row.put("ttft_ms", rs.getObject("ttft_ms"));
                    row.put("latency_ms", rs.getLong("latency_ms"));
                    row.put("status", rs.getInt("status"));
                    row.put("route_reason", rs.getString("route_reason"));
                    row.put("ts", rs.getTimestamp("ts").toInstant());
                    assertFalse(rs.next(), "one row per request id");
                    return row;
                }
            }
        });
    }

    private static long ledgerCount(String requestId) {
        return TestPg.database().withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT count(*) FROM usage_events WHERE request_id = ?")) {
                ps.setString(1, requestId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    private static long ledgerPrefixCount() {
        return TestPg.database().withConnection(conn -> {
            try (ResultSet rs = conn.createStatement().executeQuery(
                    "SELECT count(*) FROM usage_events WHERE request_id LIKE '" + ID_PREFIX + "%'")) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    /** Polls the ledger up to 20 s — the loop under test runs on its own thread. */
    private static Map<String, Object> awaitRow(String requestId) throws InterruptedException {
        for (int i = 0; i < 200 && ledgerRow(requestId) == null; i++) {
            Thread.sleep(100);
        }
        return ledgerRow(requestId);
    }

    private static void restartRedisForTheNextTest() {
        try {
            if (!TestRedis.REDIS.isRunning()) {
                TestRedis.REDIS.start();
            }
        } catch (Exception e) {
            // A docker this broken fails the next test loudly on its own.
        }
    }
}
