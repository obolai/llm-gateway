package llm.control;

import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.db.TestPg;
import llm.control.db.AuditRepository;
import llm.control.db.UsageRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminServerTest {

    private static final String TOKEN = "admin-test-token";
    private static final Database DB = TestPg.database();
    private static AdminServer server;
    private static String base;

    @BeforeAll
    static void boot() throws Exception {
        new Migrations(DB).run();
        server = new AdminServer(0, TOKEN,
                new TeamRepository(DB), new KeyRepository(DB), new AuditRepository(DB),
                new UsageRepository(DB), LogCapture.silent());
        base = server.baseUrl();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    private static HttpResponse<String> call(String method, String path, String body, boolean withToken) throws Exception {
        return call(method, path, body, withToken ? "Bearer " + TOKEN : null);
    }

    private static HttpResponse<String> call(String method, String path, String body, String authorization) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .header("content-type", "application/json");
        if (authorization != null) {
            b.header("authorization", authorization);
        }
        if (body == null) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void healthzNeedsNoAuth() throws Exception {
        assertEquals(200, call("GET", "/healthz", null, false).statusCode());
    }

    @Test
    void keyLifecycleWithAuditAndAuthFailClosed() throws Exception {
        assertEquals(401, call("POST", "/teams",
                "{\"name\":\"t1\",\"monthlyBudgetCents\":0}", false).statusCode());

        assertEquals(201, call("POST", "/teams",
                "{\"name\":\"t1\",\"monthlyBudgetCents\":0}", true).statusCode());

        HttpResponse<String> created = call("POST", "/keys",
                "{\"team\":\"t1\",\"models\":[\"glm-4.6\",\"*\"],\"dailyBudgetCents\":500,\"rpmLimit\":60}", true);
        assertEquals(201, created.statusCode());
        assertTrue(created.body().contains("\"key\":\"sk-llm-"), created.body());

        HttpResponse<String> list = call("GET", "/keys", null, true);
        assertEquals(200, list.statusCode());
        assertTrue(list.body().contains("\"team\":\"t1\""));
        assertTrue(!list.body().contains("key_hash"), "hashes never leave the server");

        long keyId = Long.parseLong(created.body().replaceAll(".*\"keyId\":(\\d+).*", "$1"));
        assertEquals(200, call("DELETE", "/keys/" + keyId, null, true).statusCode());
        assertEquals(404, call("DELETE", "/keys/" + keyId, null, true).statusCode());

        assertEquals(200, call("GET", "/usage", null, true).statusCode());
    }

    @Test
    void unknownTeamIsRejectedWithTheAdminShape() throws Exception {
        HttpResponse<String> bad = call("POST", "/keys",
                "{\"team\":\"nope\",\"models\":[\"glm-4.6\"]}", true);
        assertEquals(404, bad.statusCode());
        assertTrue(bad.body().contains("\"error\"") && bad.body().contains("\"hint\""), bad.body());
    }

    @Test
    void wrongBearerTokenFailsClosedToo() throws Exception {
        // A present-but-wrong token must fail exactly like a missing one.
        assertEquals(401, call("GET", "/keys", null, "Bearer wrong-token").statusCode());
        assertEquals(401, call("GET", "/teams", null, "Basic anything").statusCode());
    }

    @Test
    void blankModelEntryIsRejectedWithTheAdminShape() throws Exception {
        // A blank entry joins into "," which parses to an empty allowlist —
        // a key that authenticates but 403s on every model. Reject it here.
        String team = "blank-model-" + System.nanoTime();
        assertEquals(201, call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true).statusCode());

        HttpResponse<String> blankEntry = call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"\"]}", true);
        assertEquals(400, blankEntry.statusCode());
        assertTrue(blankEntry.body().contains("\"error\"") && blankEntry.body().contains("\"hint\""),
                blankEntry.body());
    }

    @Test
    void duplicateTeamConflictsAndTeamsListShowsIt() throws Exception {
        String name = "dup-" + System.nanoTime();
        assertEquals(201, call("POST", "/teams",
                "{\"name\":\"" + name + "\",\"monthlyBudgetCents\":1000}", true).statusCode());

        HttpResponse<String> again = call("POST", "/teams",
                "{\"name\":\"" + name + "\",\"monthlyBudgetCents\":1000}", true);
        assertEquals(409, again.statusCode());
        assertTrue(again.body().contains("\"error\"") && again.body().contains("\"hint\""), again.body());

        HttpResponse<String> list = call("GET", "/teams", null, true);
        assertEquals(200, list.statusCode());
        assertTrue(list.body().contains("\"name\":\"" + name + "\""), list.body());
    }

    @Test
    void malformedBodyIsRejectedWithTheAdminShape() throws Exception {
        HttpResponse<String> bad = call("POST", "/teams", "{\"name\":", true);
        assertEquals(400, bad.statusCode());
        assertTrue(bad.body().contains("\"error\"") && bad.body().contains("\"hint\""), bad.body());

        assertEquals(400, call("POST", "/keys",
                "{\"team\":\"t1\",\"models\":[]}", true).statusCode());
        assertEquals(400, call("DELETE", "/keys/not-a-number", null, true).statusCode());
    }

    @Test
    void everyMutationLandsAnAuditRow() throws Exception {
        String team = "audit-" + System.nanoTime();
        HttpResponse<String> teamCreated = call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true);
        long teamId = Long.parseLong(teamCreated.body().replaceAll(".*\"teamId\":(\\d+).*", "$1"));

        HttpResponse<String> keyCreated = call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"glm-4.6\"],\"dailyBudgetCents\":0,\"rpmLimit\":0}", true);
        long keyId = Long.parseLong(keyCreated.body().replaceAll(".*\"keyId\":(\\d+).*", "$1"));
        assertEquals(200, call("DELETE", "/keys/" + keyId, null, true).statusCode());

        // T3's deferred check: prove the rows exist, not just that nothing threw.
        assertEquals(List.of("team.create"), auditActions("team:" + teamId));
        assertEquals(List.of("key.create", "key.revoke"), auditActions("key:" + keyId));
    }

    @Test
    void usageReportsRealLedgerRows() throws Exception {
        // Empty ledger → 200 + empty events via a real SELECT, not a hardcoded list.
        HttpResponse<String> empty = call("GET", "/usage", null, true);
        assertEquals(200, empty.statusCode());
        assertTrue(empty.body().contains("\"events\":[]"), empty.body());

        String team = "ledger-" + System.nanoTime();
        long teamId = Long.parseLong(call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true)
                .body().replaceAll(".*\"teamId\":(\\d+).*", "$1"));
        long keyId = Long.parseLong(call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"glm-4.6\"],\"dailyBudgetCents\":0,\"rpmLimit\":0}", true)
                .body().replaceAll(".*\"keyId\":(\\d+).*", "$1"));
        insertUsageRow(keyId, teamId);

        HttpResponse<String> usage = call("GET", "/usage?team=" + team, null, true);
        assertEquals(200, usage.statusCode());
        // Column names must match the schema exactly, ttft_ms stays null.
        assertTrue(usage.body().contains("\"logical_model\":\"glm-4.6\""), usage.body());
        assertTrue(usage.body().contains("\"input_tokens\":7"), usage.body());
        assertTrue(usage.body().contains("\"cache_read_input_tokens\":3"), usage.body());
        assertTrue(usage.body().contains("\"cost_micros\":123"), usage.body());
        assertTrue(usage.body().contains("\"ttft_ms\":null"), usage.body());
        assertTrue(usage.body().contains("\"ts\":\"2026-10-27T12:00:00"), usage.body());

        // Filters compose: exact team, UTC day window; misses return empty.
        assertTrue(call("GET", "/usage?team=" + team + "&day=2026-10-27", null, true)
                .body().contains("\"input_tokens\":7"));
        assertTrue(call("GET", "/usage?team=" + team + "&day=2026-10-26", null, true)
                .body().contains("\"events\":[]"));
        assertTrue(call("GET", "/usage?team=no-such-team", null, true)
                .body().contains("\"events\":[]"));

        HttpResponse<String> badDay = call("GET", "/usage?day=not-a-date", null, true);
        assertEquals(400, badDay.statusCode());
        assertTrue(badDay.body().contains("\"hint\""), badDay.body());
    }

    /** Seeds one ledger row with a fixed ts so the day filter is deterministic. */
    private static void insertUsageRow(long keyId, long teamId) {
        DB.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO usage_events(key_id, team_id, session_id, logical_model, provider_model, "
                            + "provider, input_tokens, output_tokens, cache_creation_input_tokens, "
                            + "cache_read_input_tokens, cost_micros, price_book_version, ttft_ms, "
                            + "latency_ms, status, route_reason, ts, request_id) "
                            + "VALUES (?, ?, 'sess-1', 'glm-4.6', 'glm-4.6', 'glm', 7, 11, 0, 3, 123, "
                            + "'v1', NULL, 456, 200, 'test', ?, 'req-admin-usage-test-1')")) {
                ps.setLong(1, keyId);
                ps.setLong(2, teamId);
                ps.setTimestamp(3, Timestamp.from(Instant.parse("2026-10-27T12:00:00Z")));
                ps.executeUpdate();
                return null;
            }
        });
    }

    private static List<String> auditActions(String entity) {
        return DB.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT action FROM admin_audit WHERE entity = ? ORDER BY id")) {
                ps.setString(1, entity);
                try (ResultSet rs = ps.executeQuery()) {
                    List<String> actions = new ArrayList<>();
                    while (rs.next()) {
                        actions.add(rs.getString(1));
                    }
                    return actions;
                }
            }
        });
    }
}
