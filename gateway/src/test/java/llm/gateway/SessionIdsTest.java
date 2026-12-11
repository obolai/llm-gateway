package llm.gateway;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Session extraction from metadata.user_id (the affinity key). Clients have
 * shipped two shapes: a JSON object carrying session_id, and the legacy
 * flat marker string. The gateway must never log JSON punctuation from
 * either — a malformed extraction poisons grouping in the usage ledger.
 */
class SessionIdsTest {

    @Test
    void jsonUserIdYieldsCleanSessionId() {
        assertEquals("39f14736-588b-4119-8d7b-20fd467ab82b",
                SessionIds.fromUserId("{\"session_id\":\"39f14736-588b-4119-8d7b-20fd467ab82b\"}"));
    }

    @Test
    void jsonUserIdWithOtherFieldsYieldsSessionId() {
        assertEquals("c45b2bc5-5d68-4a15-bedb-f5e4328ba0f7",
                SessionIds.fromUserId(
                        "{\"user_id\":\"user_abc\",\"session_id\":\"c45b2bc5-5d68-4a15-bedb-f5e4328ba0f7\"}"));
    }

    @Test
    void legacySessionidMarkerYieldsTail() {
        assertEquals("39f14736-588b-4119-8d7b-20fd467ab82b",
                SessionIds.fromUserId("user_abc_account_def_sessionid_39f14736-588b-4119-8d7b-20fd467ab82b"));
    }

    @Test
    void legacyUnderscoreMarkerYieldsTail() {
        assertEquals("xyz", SessionIds.fromUserId("user_abc_session_xyz"));
    }

    @Test
    void unmarkedUserIdPassesThroughUnchanged() {
        assertEquals("plain-user", SessionIds.fromUserId("plain-user"));
    }

    @Test
    void jsonWithoutSessionIdFallsBackToRaw() {
        assertEquals("{\"other\":\"x\"}", SessionIds.fromUserId("{\"other\":\"x\"}"));
    }

    @Test
    void malformedJsonFallsBackToRaw() {
        assertEquals("{session_id\": oops", SessionIds.fromUserId("{session_id\": oops"));
    }

    @Test
    void nullUserIdStaysNull() {
        assertNull(SessionIds.fromUserId(null));
    }

    @Test
    void aNulBearingUserIdYieldsNoSessionId() {
        assertNull(SessionIds.fromUserId("a\u0000b"),
                "a session id the ledger cannot store is unknown, not stored anyway");
    }

    @Test
    void aNulBearingJsonSessionIdYieldsNoSessionId() {
        assertNull(SessionIds.fromUserId("{\"session_id\":\"a\\u0000b\"}"));
    }

    @Test
    void anUnpairedHighSurrogateYieldsNoSessionId() {
        assertNull(SessionIds.fromUserId("a\ud800b"),
                "an id the publish wire mangles to '?' is unknown, not silently re-keyed");
    }

    @Test
    void anUnpairedLowSurrogateYieldsNoSessionId() {
        assertNull(SessionIds.fromUserId("\udc00ab"),
                "a low surrogate with no high before it is unknown, not silently re-keyed");
    }

    @Test
    void aTrailingHighSurrogateYieldsNoSessionId() {
        assertNull(SessionIds.fromUserId("ab\ud800"),
                "a high surrogate at the string's end pairs with nothing");
    }

    @Test
    void anUnpairedSurrogateInJsonSessionIdYieldsNoSessionId() {
        assertNull(SessionIds.fromUserId("{\"session_id\":\"a\\ud800b\"}"));
    }

    @Test
    void aPairedSurrogatePassesThroughUntouched() {
        assertEquals("a\ud83d\ude00b", SessionIds.fromUserId("a\ud83d\ude00b"),
                "a paired surrogate is a real supplementary character the ledger stores fine");
    }
}
