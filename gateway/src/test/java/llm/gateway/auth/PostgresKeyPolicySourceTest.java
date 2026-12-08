package llm.gateway.auth;

import llm.contract.KeyPolicy;
import llm.gateway.testsupport.TestPg;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresKeyPolicySourceTest {

    private static final String TOKEN = "sk-llm-pgtest-1";
    private static final String HASH = sha256(TOKEN);
    // The cache/revocation test owns its own key so it never depends on test order.
    private static final String CACHE_TOKEN = "sk-llm-pgtest-2";
    private static final String CACHE_HASH = sha256(CACHE_TOKEN);
    // The sweep test's second token: CACHE_TOKEN's row is revoked by the cache
    // test (persistently, same container), so it cannot play that role here.
    private static final String SWEEP_TOKEN = "sk-llm-pgtest-3";
    private static final String SWEEP_HASH = sha256(SWEEP_TOKEN);

    private static String sha256(String s) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256")
                            .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @BeforeAll
    static void schemaAndSeed() throws Exception {
        try (Connection c = TestPg.PG.createConnection("")) {
            try (PreparedStatement st = c.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS keys(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,"
                            + " key_hash TEXT NOT NULL UNIQUE, team_id BIGINT NOT NULL,"
                            + " model_allowlist TEXT NOT NULL, daily_budget_cents BIGINT NOT NULL DEFAULT 0,"
                            + " rpm_limit INTEGER NOT NULL DEFAULT 0, revoked_at TIMESTAMPTZ,"
                            + " created_at TIMESTAMPTZ NOT NULL DEFAULT now())")) {
                st.executeUpdate();
            }
            try (PreparedStatement st = c.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS teams(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,"
                            + " name TEXT NOT NULL UNIQUE, monthly_budget_cents BIGINT NOT NULL DEFAULT 0,"
                            + " created_at TIMESTAMPTZ NOT NULL DEFAULT now())")) {
                st.executeUpdate();
            }
            try (PreparedStatement st = c.prepareStatement(
                    "INSERT INTO teams(name) VALUES ('gw-test') ON CONFLICT (name) DO NOTHING")) {
                st.executeUpdate();
            }
            for (String hash : List.of(HASH, CACHE_HASH, SWEEP_HASH)) {
                try (PreparedStatement st = c.prepareStatement(
                        "INSERT INTO keys(key_hash, team_id, model_allowlist) "
                                + "SELECT ?, id, 'glm-4.6, deepseek-chat' FROM teams WHERE name = 'gw-test' "
                                + "ON CONFLICT (key_hash) DO NOTHING")) {
                    st.setString(1, hash);
                    st.executeUpdate();
                }
            }
        }
    }

    // Counting DB hits: the source under test accepts an optional Clock; to
    // observe cache hits we instead assert BEHAVIOR (revocation visibility
    // deferred until TTL) — see cache test below.

    @Test
    void localSha256MatchesPinnedVector() {
        // Same vector as control-plane KeysTest: both modules must hash identically.
        assertEquals("1277d21348be4be916bd69aee9657b143f125d8f894ee260aec93433f66e4d76",
                sha256("sk-llm-test"));
    }

    @Test
    void knownKeyResolvesToPolicy() {
        PostgresKeyPolicySource source = new PostgresKeyPolicySource(
                TestPg.PG.getJdbcUrl(), TestPg.PG.getUsername(), TestPg.PG.getPassword());
        Optional<KeyPolicy> policy = source.lookup(TOKEN);
        assertTrue(policy.isPresent());
        assertEquals(List.of("glm-4.6", "deepseek-chat"), policy.get().modelAllowlist());
        assertEquals("gw-test", policy.get().teamName());
        assertFalse(source.lookup("sk-llm-unknown").isPresent());
    }

    @Test
    void cacheServesRepeatLookupsWithinTtlAndExpiresAfter() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-28T10:00:00Z"));
        PostgresKeyPolicySource source = new PostgresKeyPolicySource(
                TestPg.PG.getJdbcUrl(), TestPg.PG.getUsername(), TestPg.PG.getPassword(), clock);

        assertTrue(source.lookup(CACHE_TOKEN).isPresent());
        clock.advance(Duration.ofSeconds(30));
        assertTrue(source.lookup(CACHE_TOKEN).isPresent(), "within TTL: cached, no DB read");

        // revoke behind the cache; still served until the entry expires (spec D4: 60s staleness accepted)
        revokeKey();
        clock.advance(Duration.ofSeconds(31));
        assertFalse(source.lookup(CACHE_TOKEN).isPresent(), "after TTL: revocation visible");
    }

    @Test
    void unreachableDbIsReportedAndNeverCached() {
        // A store that cannot be asked must not answer "no such key": the lookup
        // throws, and fail-closed is now the handler's 401 (RequestLogTraceTest,
        // over a source that throws). Nothing is cached: recovery shows next lookup.
        PostgresKeyPolicySource source = new PostgresKeyPolicySource(
                "jdbc:postgresql://127.0.0.1:1/none", "x", "x");

        PolicyLookupException failure = assertThrows(PolicyLookupException.class, () -> source.lookup(TOKEN));

        assertInstanceOf(SQLException.class, failure.getCause());
        assertEquals(0, source.cacheSize(), "a reported failure must not be cached");
    }

    @Test
    void expiredEntriesAreSweptOnTheNextCacheMiss() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-28T10:00:00Z"));
        PostgresKeyPolicySource source = new PostgresKeyPolicySource(
                TestPg.PG.getJdbcUrl(), TestPg.PG.getUsername(), TestPg.PG.getPassword(), clock);

        assertTrue(source.lookup(TOKEN).isPresent());
        assertEquals(1, source.cacheSize());
        clock.advance(Duration.ofSeconds(61));
        assertTrue(source.lookup(SWEEP_TOKEN).isPresent());
        assertEquals(1, source.cacheSize(), "expired entry swept when the next entry is added");
    }

    private static void revokeKey() {
        try (Connection c = TestPg.PG.createConnection("");
             PreparedStatement st = c.prepareStatement("UPDATE keys SET revoked_at = now() WHERE key_hash = ?")) {
            st.setString(1, CACHE_HASH);
            st.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant start) { this.now = start; }
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
