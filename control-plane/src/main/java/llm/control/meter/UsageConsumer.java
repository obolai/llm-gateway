package llm.control.meter;

import llm.contract.UsageEvent;
import llm.contract.UsageJson;
import llm.control.db.Database;
import llm.log.Log;
import llm.log.LogLevel;

import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.List;

/**
 * The ledger's consumer: one loop under one fixed consumer name that
 * appends each event it reads to the usage ledger and acks it. Its own
 * pending entries are drained before new ones are read, so a crash between
 * insert and ack replays the entry, and the insert conflicts away on the
 * request id. An entry that cannot become a row — trimmed from the stream
 * while pending, or a body the codec refuses — is acked with one warn line
 * and never revisited: the producer is the gateway, and the request log
 * sharing the id is the recovery path — and a row the database refuses
 * deterministically (SQLSTATE class 22 or 23) is the same kind of dead end,
 * dropped with one warn line naming the SQLSTATE. Nothing kills the loop; a
 * Redis or database that is down means retries, not a dead consumer.
 */
public final class UsageConsumer {

    private static final String STREAM = "usage:events";
    private static final String GROUP = "ledger-writer";
    private static final String CONSUMER = "ledger-writer-0";

    /** How long an idle loop waits before polling again. */
    private static final long POLL_MS = 500;

    /** How long a loop whose write failed waits before re-reading the entry. */
    private static final long WRITE_BACKOFF_MS = 5_000;

    private static final String ENSURE_GROUP = """
            -- KEYS[1]=stream  ARGV[1]=group
            if pcall(function()
              redis.call('XGROUP', 'CREATE', KEYS[1], ARGV[1], '0', 'MKSTREAM')
            end) then return 1 else return 0 end
            """;

    private static final String READ_ONE = """
            -- KEYS[1]=stream  ARGV: group, consumer, id ('0'=own pending, '>'=new)
            -- returns a flat array [id, field, value, ...] or {} when nothing to read
            local r = redis.call('XREADGROUP', 'GROUP', ARGV[1], ARGV[2],
                                 'COUNT', 1, 'STREAMS', KEYS[1], ARGV[3])
            if not r then return {} end
            local entries = r[1][2]
            if #entries == 0 then return {} end
            local out = {}
            local fields = entries[1]
            out[1] = fields[1]
            if not fields[2] then return out end
            for j = 1, #fields[2] do out[j + 1] = fields[2][j] end
            return out
            """;

    private static final String ACK =
            "redis.call('XACK', KEYS[1], ARGV[1], ARGV[2]); return 1";

    private static final String INSERT = """
            INSERT INTO usage_events (key_id, team_id, session_id, logical_model, provider_model,
              provider, input_tokens, output_tokens, cache_creation_input_tokens, cache_read_input_tokens,
              cost_micros, price_book_version, ttft_ms, latency_ms, status, route_reason, ts, request_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (request_id) DO NOTHING
            """;

    private final Database db;
    private final StreamRedisReader redis;
    private final Log log;

    public UsageConsumer(Database db, StreamRedisReader redis, Log log) {
        this.db = db;
        this.redis = redis;
        this.log = log;
    }

    /**
     * The production loop: ensure the group, then forever — drain one own
     * pending entry, else read one new entry, else sleep. Interrupting the
     * running thread stops it.
     */
    public void run() {
        boolean groupReady = false;
        boolean streamFailureLogged = false;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (!groupReady) {
                    ensureGroup();
                    groupReady = true;
                }
                if (!stepOnce()) {
                    sleep(POLL_MS);
                }
                streamFailureLogged = false;
            } catch (IOException e) {
                // A Redis that came back empty may have lost the group with
                // everything else; re-ensuring is a no-op when it did not.
                groupReady = false;
                if (!streamFailureLogged) {
                    log.log(LogLevel.WARN, "usage_stream_unreadable", e);
                    streamFailureLogged = true;
                }
                sleep(POLL_MS);
            } catch (Exception e) {
                // Nothing anticipated reaches here, and whatever entry was
                // mid-flight is still unacked, so retrying is safe. The loop
                // outlives the surprise; it does not die on it.
                log.log(LogLevel.WARN, "usage_loop_retry", e);
                sleep(WRITE_BACKOFF_MS);
            }
        }
    }

    /** Creates the group if it is missing, at id 0 so a backlog is consumed. */
    public void ensureGroup() throws IOException {
        redis.evalLong(ENSURE_GROUP, List.of(STREAM), List.of(GROUP));
    }

    /**
     * Reads one entry with the consumer's own script: {@code "0"} returns
     * this consumer's pending entries, {@code ">"} the never-delivered ones.
     *
     * @return the flat entry [id, field, value, ...], or an empty list when there is nothing to read
     */
    public List<String> readOne(String id) throws IOException {
        return redis.evalStrings(READ_ONE, List.of(STREAM), List.of(GROUP, CONSUMER, id));
    }

    /**
     * One iteration of the loop: drain one own pending entry, else read one
     * new entry and handle it.
     *
     * @return whether an entry was read and handled
     */
    public boolean stepOnce() throws IOException {
        List<String> entry = readOne("0");
        if (entry.isEmpty()) {
            entry = readOne(">");
        }
        if (entry.isEmpty()) {
            return false;
        }
        handle(entry);
        return true;
    }

    /** One entry end to end: row first, ack second, so a failure between them replays harmlessly. */
    private void handle(List<String> entry) throws IOException {
        String id = entry.get(0);
        String body = eventBody(entry);
        if (body == null || body.isBlank()) {
            // Trimmed from the stream while pending, or written without the
            // event field: the bytes are recoverable from the request log.
            log.warn("usage_event_lost", "id", id);
            ack(id);
            return;
        }
        UsageEvent event;
        long keyId;
        try {
            event = UsageJson.deserialize(body);
            // The key id travels as a string; one that is not a number is a
            // malformed event, not a failed write, and must not retry forever.
            keyId = Long.parseLong(event.keyId());
            // A null where the ledger column refuses one is the same: the
            // insert would fail on every retry and starve the entries behind.
            requireLedgerFields(event);
        } catch (RuntimeException e) {
            log.warn("usage_event_dropped", "id", id);
            ack(id);
            return;
        }
        try {
            insert(event, keyId);
        } catch (RuntimeException e) {
            String sqlState = sqlStateOf(e);
            if (deterministicRefusal(sqlState)) {
                // A data exception (22) or integrity violation (23) fails
                // every retry identically, so the entry is poison at the
                // pending-list head. Dropped with the SQLSTATE alone: the
                // exception and its SQL message can quote the failing row,
                // and event bytes never reach a log line.
                log.warn("usage_event_dropped", "id", id, "sqlstate", sqlState);
                ack(id);
                return;
            }
            // Everything else — connection, transaction, resources, operator
            // intervention, or no SQLSTATE at all — may pass on a retry; the
            // entry stays pending and is re-read on the next loop, where the
            // insert conflicts away.
            log.log(LogLevel.WARN, "usage_event_deferred", e, "id", id);
            sleep(WRITE_BACKOFF_MS);
            return;
        }
        ack(id);
    }

    /**
     * The first SQLSTATE in the cause chain, or null when no SQLException
     * carries one — the classification keys on the code, never the message.
     */
    private static String sqlStateOf(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    /**
     * Whether the database raises this failure identically on every retry:
     * class 22 (data exception) and class 23 (integrity violation) say the
     * row itself is unstorable; all other classes say the moment is bad, not
     * the row, and earn a retry.
     */
    private static boolean deterministicRefusal(String sqlState) {
        return sqlState != null && (sqlState.startsWith("22") || sqlState.startsWith("23"));
    }

    /**
     * The fields whose ledger columns refuse null. A null elsewhere survives
     * the insert; a null here fails it deterministically, which would retry
     * forever — the same starvation a non-numeric key id causes.
     */
    private static void requireLedgerFields(UsageEvent event) {
        if (event.logicalModel() == null || event.providerModel() == null || event.provider() == null
                || event.routeReason() == null || event.requestId() == null
                || event.priceBookVersion() == null || event.ts() == null) {
            throw new IllegalArgumentException("usage event misses a ledger-required field");
        }
    }

    /** The value of the one field this consumer reads; field/value pairs start after the id. */
    private static String eventBody(List<String> entry) {
        for (int i = 1; i + 1 < entry.size(); i += 2) {
            if ("event".equals(entry.get(i))) {
                return entry.get(i + 1);
            }
        }
        return null;
    }

    private void ack(String id) throws IOException {
        redis.evalLong(ACK, List.of(STREAM), List.of(GROUP, id));
    }

    private void insert(UsageEvent event, long keyId) {
        db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(INSERT)) {
                ps.setLong(1, keyId);
                ps.setLong(2, event.teamId());
                ps.setString(3, event.sessionId());
                ps.setString(4, event.logicalModel());
                ps.setString(5, event.providerModel());
                ps.setString(6, event.provider());
                ps.setLong(7, event.inputTokens());
                ps.setLong(8, event.outputTokens());
                ps.setLong(9, event.cacheCreationTokens());
                ps.setLong(10, event.cacheReadTokens());
                if (event.costMicros() == null) {
                    ps.setNull(11, Types.BIGINT);
                } else {
                    ps.setLong(11, event.costMicros());
                }
                ps.setString(12, event.priceBookVersion());
                if (event.ttftMs() < 0) {
                    ps.setNull(13, Types.BIGINT);
                } else {
                    ps.setLong(13, event.ttftMs());
                }
                ps.setLong(14, event.latencyMs());
                ps.setInt(15, event.status());
                ps.setString(16, event.routeReason());
                ps.setTimestamp(17, Timestamp.from(event.ts()));
                ps.setString(18, event.requestId());
                ps.executeUpdate();
                return null;
            }
        });
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
