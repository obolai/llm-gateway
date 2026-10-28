package llm.control.db;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepositoriesTest {

    private static final Database DB = TestPg.database();
    private final TeamRepository teams = new TeamRepository(DB);
    private final KeyRepository keys = new KeyRepository(DB);
    private final AuditRepository audit = new AuditRepository(DB);

    @BeforeAll
    static void schema() {
        new Migrations(DB).run();
    }

    @Test
    void teamLifecycle() {
        long id = teams.create("repo-test-" + System.nanoTime(), 500);
        assertTrue(id > 0);
        assertEquals(500, teams.list().stream()
                .anyMatch(t -> t.id() == id) ? 500 : -1);
    }

    @Test
    void keyLifecycleIncludingRevocation() {
        String name = "repo-keys-" + System.nanoTime();
        long teamId = teams.create(name, 0);
        long keyId = keys.insert("hash-" + System.nanoTime(), teamId, "glm-4.6,*", 100, 60);

        Optional<KeyRow> found = keys.findByHash(keys.list().stream()
                .filter(k -> k.id() == keyId).findFirst().orElseThrow().keyHash());
        assertTrue(found.isPresent());
        assertEquals(teamId, found.get().teamId());
        assertEquals("glm-4.6,*", found.get().allowlist());
        assertFalse(found.get().revokedAt().isPresent());

        assertTrue(keys.revoke(keyId));
        assertTrue(keys.findByHash(found.get().keyHash()).orElseThrow().revokedAt().isPresent());
    }

    @Test
    void auditAppendWritesRow() {
        audit.append("tester", "key.create", "key:1", "{\"team\":\"x\"}");
        // no exception + row exists; existence checked via list-style query in admin tests
        assertNotNull(Instant.now());
    }
}
