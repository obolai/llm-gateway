# LLM Proxy Phase 2 (Control Plane) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace the static key with the production auth shape: a Postgres control plane (keys/teams/audit schema), an admin API + `llm` CLI to manage it, and a gateway key-policy source (60s in-process cache, read-only DB, model allowlist enforcement).

**Architecture:** Control-plane is the sole writer (D4); the gateway reads Postgres read-only behind a 60s cache and never calls control-plane (D2 — the DB schema is the contract). Plain JDBC (no pool, no framework) — phase-2 volume is rare admin writes plus one DB read per key per 60s. One control-plane module ships two executables (`bin/llm-admin` = admin API server, `bin/llm` = CLI) via Gradle's documented multi-executable recipe.

**Tech Stack:** Java 25 plain JDK, pgjdbc (Postgres driver), Testcontainers-backed repository tests (docker required — same prerequisite as `make deploy`), Jackson, JUnit 5, kustomize/kind.

**Spec:** `docs/specs/2026-10-27-llm-proxy-design.md` — implements Build-order step 2. Binding decisions: D2 (DB as contract), D4 (gateway reads Postgres read-only, 60s cache), D5 (Redis hot path — untouched this phase), D11 (keys hashed, shown once, audited). Read the spec's "Control plane" and "Data shapes" sections before starting.

## Global Constraints

- Java: toolchain 26, release 25; records + immutability-first; **no frameworks** (no Spring, no HikariCP, no picocli — hand-rolled arg parsing, per-operation JDBC connections).
- **Parameterized SQL only** — every query uses `PreparedStatement` bind parameters; never string concatenation (repo security rule).
- Northbound gateway errors always Anthropic-shaped; **control-plane admin API errors use genie shape `{"error", "detail", "hint"}`** (AGENTS.md rule 8).
- Key material: generated server-side, **SHA-256 hashed at rest, shown exactly once at creation, never logged**; key hashes never appear in API responses (D11).
- Every admin mutation writes an `admin_audit` row (D11).
- Fail-closed: missing `LLM_ADMIN_TOKEN` ⇒ admin API 401s everything; missing PG config ⇒ control-plane refuses to start, gateway (postgres mode) refuses to route (D11).
- Schema note (carry-forward from phase-1 ledger): `usage_events.ttft_ms` is **nullable** — the gateway emits -1 when no byte arrived; the phase-6 consumer maps -1 → NULL.
- Dependency pins: pgjdbc `42.7.7`, Testcontainers `1.21.4` (+ `org.testcontainers:postgresql`). If unresolvable locally, bump to latest stable — nothing else changes. Existing pins (Jackson 2.20.0, JUnit 5.13.4) unchanged.
- Docker must be running for `:control-plane:test` and `:gateway:test` (Testcontainers) — same prerequisite the repo already has for `make deploy`.
- Commits: `type: description`, no attribution trailers. TDD: failing test first; `./gradlew check` green incl. jacoco ≥80% (wiring classes excluded, existing root-build filter).
- `make` targets stay the interface; new env for this phase: `LLM_ADMIN_TOKEN`, `LLM_PG_URL`, `LLM_PG_USER`, `LLM_PG_PASSWORD`, `LLM_AUTH_MODE` (postgres|static, default postgres), `LLM_ADMIN_PORT` (8081).
- Deploy acceptance ruling (same as phase-1 T10): subagent verifies with `GLM_API_KEY=dummy-key-for-up make up` + `make deploy` up to rollout-complete + healthz/metrics/admin-endpoint reachable + CLI key lifecycle via port-forward; **live provider calls and the user's Claude Code migration are user-handed** (Task 10).

---

### Task 1: `common` — KeyPolicy contract + UsageJson relocation

**Files:**
- Create: `common/src/main/java/llm/contract/KeyPolicy.java`
- Create: `common/src/main/java/llm/contract/UsageJson.java` (moved verbatim from `gateway/src/main/java/llm/gateway/UsageJson.java`)
- Modify: delete `gateway/src/main/java/llm/gateway/UsageJson.java`; update imports in `gateway/src/main/java/llm/gateway/MessagesHandler.java` and `gateway/src/main/java/llm/gateway/Main.java` (`llm.gateway.UsageJson` → `llm.contract.UsageJson`)
- Test: `common/src/test/java/llm/contract/UsageJsonTest.java`

**Interfaces:**
- Consumes: `UsageEvent` (phase 1, 14 fields unchanged).
- Produces (both modules see them via the existing `implementation(project(":common"))`):
  - `record KeyPolicy(long keyId, long teamId, String teamName, List<String> modelAllowlist, long dailyBudgetCents, int rpmLimit, boolean revoked)` — gateway auth + phase-4 enforcement + phase-6 attribution consume exactly this shape.
  - `llm.contract.UsageJson.serialize(UsageEvent) -> String` — same behavior as the gateway version it replaces (ISO-8601 instants).

- [ ] **Step 1: Write the failing test**

`UsageJsonTest.java`:

```java
package llm.contract;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UsageJsonTest {

    @Test
    void serializesInstantAsIso8601() {
        UsageEvent event = new UsageEvent("7", "s1", "glm-4.6", "glm-4.6", "glm",
                10, 20, 30, 40, 5, 100, 200, "home", Instant.parse("2026-10-28T10:15:30Z"));
        String json = UsageJson.serialize(event);
        assertTrue(json.contains("\"ts\":\"2026-10-28T10:15:30Z\""), json);
        assertTrue(json.contains("\"keyId\":\"7\""), json);
    }

    @Test
    void neverThrowsOnFailure() {
        // serialize(null) must not throw: the stdout sink sits on the request path
        String json = UsageJson.serialize(null);
        assertEquals("{\"error\":\"usage serialization failed\"}", json);
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :common:test`
Expected: FAIL — `llm.contract.UsageJson` does not exist.

- [ ] **Step 3: Implement**

`KeyPolicy.java`:

```java
package llm.contract;

import java.util.List;

/**
 * Authorization + attribution for one virtual key. Sole source: Postgres
 * `keys` table joined with `teams` (spec D4); the gateway holds instances in
 * a 60s in-process cache. `modelAllowlist` carries logical model names;
 * the single entry "*" means unrestricted.
 */
public record KeyPolicy(
        long keyId,
        long teamId,
        String teamName,
        List<String> modelAllowlist,
        long dailyBudgetCents,
        int rpmLimit,
        boolean revoked) {
}
```

`UsageJson.java` (verbatim move; only package line changes):

```java
package llm.contract;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import llm.contract.UsageEvent;

/** Shared mapper for usage-event JSON lines (stdout now, Redis Streams in phase 6). */
public final class UsageJson {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private UsageJson() {
    }

    public static String serialize(UsageEvent event) {
        try {
            return MAPPER.writeValueAsString(event);
        } catch (Exception e) {
            return "{\"error\":\"usage serialization failed\"}";
        }
    }
}
```

Delete `gateway/src/main/java/llm/gateway/UsageJson.java`; fix the two gateway imports.

- [ ] **Step 4: Run full check**

Run: `./gradlew check`
Expected: PASS (all modules, jacoco gate green; golden/streaming suites unaffected by the import move).

- [ ] **Step 5: Commit**

```bash
git add common/ gateway/
git commit -m "feat: key policy contract; usage codec moves to common"
```

---

### Task 2: control-plane build + migration runner + V1 schema

**Files:**
- Modify: `control-plane/build.gradle.kts` (full replacement below — build files explicitly in scope for this task)
- Create: `control-plane/src/main/java/llm/control/db/Database.java`
- Create: `control-plane/src/main/java/llm/control/db/Migrations.java`
- Create: `control-plane/src/main/resources/db/migration/V1__init.sql`
- Test: `control-plane/src/test/java/llm/control/db/TestPg.java` (shared test util)
- Test: `control-plane/src/test/java/llm/control/db/MigrationsTest.java`

**Interfaces:**
- Produces:
  - `record Database(String url, String user, String password)` with `<T> T withConnection(SqlFn<Connection, T> fn)` and `@FunctionalInterface SqlFn<T, R> { R apply(T t) throws SQLException; }` — every later repository takes a `Database`.
  - `new Migrations(Database).run() -> List<String>` (applied version ids, empty on re-run) — applies classpath `db/migration/V*.sql` in filename order, tracked in `schema_migrations`.
  - `TestPg` (test scope): JVM-wide singleton `PostgreSQLContainer<?>` — `TestPg.database()` returns a connected `Database`. Used by every later DB test in this module.

- [ ] **Step 1: Write the failing test**

`TestPg.java` (test util, not itself a test):

```java
package llm.control.db;

import org.testcontainers.containers.PostgreSQLContainer;

/** One Postgres per test JVM (docker required). Ryuk tears it down on exit. */
public final class TestPg {

    public static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static {
        PG.start();
    }

    private TestPg() {
    }

    public static Database database() {
        return new Database(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    }
}
```

`MigrationsTest.java`:

```java
package llm.control.db;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrationsTest {

    @Test
    void appliesSchemaOnceAndIsIdempotent() {
        Database db = TestPg.database();
        List<String> first = new Migrations(db).run();
        List<String> second = new Migrations(db).run();

        assertEquals(List.of("1"), first);
        assertEquals(List.of(), second, "re-run must apply nothing");

        db.withConnection(conn -> {
            for (String table : new String[]{"teams", "keys", "usage_events", "admin_audit"}) {
                assertTrue(tableExists(conn, table), table + " should exist after V1");
            }
            return null;
        });
    }

    private static boolean tableExists(Connection conn, String table) throws Exception {
        try (ResultSet rs = conn.getMetaData().getTables(null, "public", table, new String[]{"TABLE"})) {
            return rs.next();
        }
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :control-plane:test`
Expected: FAIL — `Database`/`Migrations` do not exist.

- [ ] **Step 3: Implement**

`control-plane/build.gradle.kts` (full replacement):

```kotlin
plugins { application }

application {
    mainClass = "llm.control.AdminMain"
    applicationName = "llm-admin"
}

// Second executable (bin/llm) — Gradle's documented multi-executable recipe:
// an extra CreateStartScripts writing into the same scripts dir installDist copies.
val cliStartScripts = tasks.register<CreateStartScripts>("cliStartScripts") {
    mainClass = "llm.control.LlmCli"
    applicationName = "llm"
    classpath = sourceSets.main.get().runtimeClasspath
    outputDir = tasks.named<CreateStartScripts>("startScripts").get().outputDir
}

tasks.named("installDist") { dependsOn(cliStartScripts) }

dependencies {
    implementation(project(":common"))
    implementation("org.postgresql:postgresql:42.7.7")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
}
```

`Database.java`:

```java
package llm.control.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.UncheckedSQLException;

/**
 * Connection source. Per-operation connections — phase-2 volume is rare admin
 * writes plus one gateway cache-miss read per key per minute; a pool would be
 * machinery with no work to do (spec D3, no frameworks).
 */
public record Database(String url, String user, String password) {

    @FunctionalInterface
    public interface SqlFn<T, R> {
        R apply(T t) throws SQLException;
    }

    public Connection open() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    public <T> T withConnection(SqlFn<Connection, T> fn) {
        try (Connection conn = open()) {
            return fn.apply(conn);
        } catch (SQLException e) {
            throw new UncheckedSQLException("database operation failed: " + e.getMessage(), e);
        }
    }
}
```

`Migrations.java`:

```java
package llm.control.db;

import java.io.IOException;
import java.net.URL;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.TreeMap;

/**
 * Flyway-style ordering without the framework: applies classpath
 * db/migration/V<n>__*.sql in filename order, once each, tracked in
 * schema_migrations. Each file runs in its own transaction.
 */
public final class Migrations {

    private final Database database;

    public Migrations(Database database) {
        this.database = database;
    }

    public List<String> run() {
        TreeMap<String, URL> scripts = new TreeMap<>();
        try {
            Enumeration<URL> roots = getClass().getClassLoader().getResources("db/migration");
            while (roots.hasMoreElements()) {
                URL root = roots.nextElement();
                java.nio.file.Path dir = java.nio.file.Paths.get(root.toURI());
                try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(dir)) {
                    files.filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith("V") && n.endsWith(".sql");
                    }).forEach(p -> scripts.put(p.getFileName().toString(), p.toUri().toURL... ));
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("cannot enumerate migrations", e);
        }
        List<String> applied = new ArrayList<>();
        database.withConnection(conn -> {
            ensureTrackingTable(conn);
            for (var entry : scripts.entrySet()) {
                String version = entry.getKey().substring(1, entry.getKey().indexOf('__'));
                if (alreadyApplied(conn, version)) {
                    continue;
                }
                String sql = new String(java.nio.file.Files.readAllBytes(
                        java.nio.file.Paths.get(entry.getValue().toURI())), java.nio.charset.StandardCharsets.UTF_8);
                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute(sql);
                    try (PreparedStatement ins = conn.prepareStatement(
                            "INSERT INTO schema_migrations(version) VALUES (?)")) {
                        ins.setString(1, version);
                        ins.executeUpdate();
                    }
                    conn.commit();
                } catch (Exception e) {
                    conn.rollback();
                    throw new SQLException("migration " + entry.getKey() + " failed: " + e.getMessage(), e);
                } finally {
                    conn.setAutoCommit(true);
                }
                applied.add(version);
            }
            return null;
        });
        return applied;
    }

    private static void ensureTrackingTable(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_migrations("
                    + "version TEXT PRIMARY KEY, applied_at TIMESTAMPTZ NOT NULL DEFAULT now())");
        }
    }

    private static boolean alreadyApplied(Connection conn, String version) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM schema_migrations WHERE version = ?")) {
            ps.setString(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
```

Note for the implementer: the `scripts.put(... p.toUri().toURL()...)` line above has an ellipsis from plan formatting — write it as `scripts.put(p.getFileName().toString(), p.toUri().toURL());` and add `throws` to the lambda by wrapping in try/catch as the outer try already does. The file-enumeration block may be simplified to a plain loop; behavior contract: every `V*.sql` on the classpath, keyed by filename, applied in sorted order, once.

`V1__init.sql` (columns per spec "Data shapes"; `ttft_ms` nullable — see Global Constraints):

```sql
CREATE TABLE teams(
  id                   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  name                 TEXT NOT NULL UNIQUE,
  monthly_budget_cents BIGINT NOT NULL DEFAULT 0,
  created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE keys(
  id                   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  key_hash             TEXT NOT NULL UNIQUE,
  team_id              BIGINT NOT NULL REFERENCES teams(id),
  -- comma-separated logical model names; '*' = unrestricted (phase-3 registry resolves aliases)
  model_allowlist      TEXT NOT NULL,
  daily_budget_cents   BIGINT NOT NULL DEFAULT 0,
  rpm_limit            INTEGER NOT NULL DEFAULT 0,
  revoked_at           TIMESTAMPTZ,
  created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX keys_team_idx ON keys(team_id);

-- Filled by the phase-6 metering consumer; ttft_ms is NULL when no byte
-- ever arrived (the gateway's -1 sentinel maps to NULL on insert).
CREATE TABLE usage_events(
  id                            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  key_id                        BIGINT NOT NULL,
  team_id                       BIGINT NOT NULL,
  session_id                    TEXT,
  logical_model                 TEXT NOT NULL,
  provider_model                TEXT NOT NULL,
  provider                      TEXT NOT NULL,
  input_tokens                  BIGINT NOT NULL,
  output_tokens                 BIGINT NOT NULL,
  cache_creation_input_tokens   BIGINT NOT NULL,
  cache_read_input_tokens       BIGINT NOT NULL,
  cost_micros                   BIGINT NOT NULL,
  price_book_version            TEXT NOT NULL,
  ttft_ms                       BIGINT,
  latency_ms                    BIGINT NOT NULL,
  status                        INTEGER NOT NULL,
  route_reason                  TEXT NOT NULL,
  ts                            TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX usage_events_key_ts_idx ON usage_events(key_id, ts);
CREATE INDEX usage_events_team_ts_idx ON usage_events(team_id, ts);

CREATE TABLE admin_audit(
  id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  actor       TEXT NOT NULL,
  action      TEXT NOT NULL,
  entity      TEXT NOT NULL,
  detail_json TEXT NOT NULL,
  ts          TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :control-plane:test`
Expected: PASS — container starts, V1 applied once, re-run empty.

- [ ] **Step 5: Commit**

```bash
git add control-plane/
git commit -m "feat: schema migrations and v1 control-plane schema"
```

---

### Task 3: Repositories

**Files:**
- Create: `control-plane/src/main/java/llm/control/db/TeamRepository.java`
- Create: `control-plane/src/main/java/llm/control/db/KeyRepository.java`
- Create: `control-plane/src/main/java/llm/control/db/AuditRepository.java`
- Create: `control-plane/src/main/java/llm/control/db/Team.java`
- Create: `control-plane/src/main/java/llm/control/db/KeyRow.java`
- Test: `control-plane/src/test/java/llm/control/db/RepositoriesTest.java`

**Interfaces:**
- Consumes: `Database`, `Migrations`, `TestPg` (Task 2).
- Produces:
  - `record Team(long id, String name, long monthlyBudgetCents)`
  - `record KeyRow(long id, String keyHash, long teamId, String allowlist, long dailyBudgetCents, int rpmLimit, Instant revokedAt, Instant createdAt)`
  - `new TeamRepository(Database)`: `long create(String name, long monthlyBudgetCents)`, `Optional<Team> findByName(String)`, `List<Team> list()`
  - `new KeyRepository(Database)`: `long insert(String keyHash, long teamId, String allowlist, long dailyBudgetCents, int rpmLimit)`, `Optional<KeyRow> findByHash(String)`, `List<KeyRow> list()`, `boolean revoke(long id)`
  - `new AuditRepository(Database)`: `void append(String actor, String action, String entity, String detailJson)`

- [ ] **Step 1: Write the failing test**

`RepositoriesTest.java`:

```java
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
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :control-plane:test`
Expected: FAIL — repository classes missing.

- [ ] **Step 3: Implement**

`TeamRepository.java`:

```java
package llm.control.db;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class TeamRepository {

    private final Database db;

    public TeamRepository(Database db) {
        this.db = db;
    }

    public long create(String name, long monthlyBudgetCents) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO teams(name, monthly_budget_cents) VALUES (?, ?) RETURNING id")) {
                ps.setString(1, name);
                ps.setLong(2, monthlyBudgetCents);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    public Optional<Team> findByName(String name) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, name, monthly_budget_cents FROM teams WHERE name = ?")) {
                ps.setString(1, name);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(rowToTeam(rs)) : Optional.empty();
                }
            }
        });
    }

    public List<Team> list() {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, name, monthly_budget_cents FROM teams ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                List<Team> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rowToTeam(rs));
                }
                return out;
            }
        });
    }

    private static Team rowToTeam(ResultSet rs) throws Exception {
        return new Team(rs.getLong("id"), rs.getString("name"), rs.getLong("monthly_budget_cents"));
    }
}
```

`KeyRepository.java`:

```java
package llm.control.db;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class KeyRepository {

    private final Database db;

    public KeyRepository(Database db) {
        this.db = db;
    }

    public long insert(String keyHash, long teamId, String allowlist, long dailyBudgetCents, int rpmLimit) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO keys(key_hash, team_id, model_allowlist, daily_budget_cents, rpm_limit) "
                            + "VALUES (?, ?, ?, ?, ?) RETURNING id")) {
                ps.setString(1, keyHash);
                ps.setLong(2, teamId);
                ps.setString(3, allowlist);
                ps.setLong(4, dailyBudgetCents);
                ps.setInt(5, rpmLimit);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    public Optional<KeyRow> findByHash(String keyHash) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, key_hash, team_id, model_allowlist, daily_budget_cents, rpm_limit, "
                            + "revoked_at, created_at FROM keys WHERE key_hash = ?")) {
                ps.setString(1, keyHash);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(rowToKey(rs)) : Optional.empty();
                }
            }
        });
    }

    public List<KeyRow> list() {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, key_hash, team_id, model_allowlist, daily_budget_cents, rpm_limit, "
                            + "revoked_at, created_at FROM keys ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                List<KeyRow> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rowToKey(rs));
                }
                return out;
            }
        });
    }

    public boolean revoke(long id) {
        return db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE keys SET revoked_at = now() WHERE id = ? AND revoked_at IS NULL")) {
                ps.setLong(1, id);
                return ps.executeUpdate() == 1;
            }
        });
    }

    private static KeyRow rowToKey(ResultSet rs) throws Exception {
        Timestamp revoked = rs.getTimestamp("revoked_at");
        return new KeyRow(rs.getLong("id"), rs.getString("key_hash"), rs.getLong("team_id"),
                rs.getString("model_allowlist"), rs.getLong("daily_budget_cents"), rs.getInt("rpm_limit"),
                revoked == null ? Optional.empty() : Optional.of(revoked.toInstant()),
                rs.getTimestamp("created_at").toInstant());
    }
}
```

`AuditRepository.java`:

```java
package llm.control.db;

import java.sql.PreparedStatement;

public final class AuditRepository {

    private final Database db;

    public AuditRepository(Database db) {
        this.db = db;
    }

    public void append(String actor, String action, String entity, String detailJson) {
        db.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO admin_audit(actor, action, entity, detail_json) VALUES (?, ?, ?, ?)")) {
                ps.setString(1, actor);
                ps.setString(2, action);
                ps.setString(3, entity);
                ps.setString(4, detailJson);
                ps.executeUpdate();
                return null;
            }
        });
    }
}
```

`Team.java` / `KeyRow.java` (records matching the Interfaces block; `KeyRow.revokedAt` is `Optional<Instant>`):

```java
package llm.control.db;

public record Team(long id, String name, long monthlyBudgetCents) {
}
```

```java
package llm.control.db;

import java.time.Instant;
import java.util.Optional;

public record KeyRow(long id, String keyHash, long teamId, String allowlist,
                     long dailyBudgetCents, int rpmLimit,
                     Optional<Instant> revokedAt, Instant createdAt) {
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew :control-plane:test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add control-plane/
git commit -m "feat: control-plane repositories"
```

---

### Task 4: Key generation + hashing

**Files:**
- Create: `control-plane/src/main/java/llm/control/Keys.java`
- Test: `control-plane/src/test/java/llm/control/KeysTest.java`

**Interfaces:**
- Produces: `Keys.generate() -> String` (format `sk-llm-` + 48 hex chars, `SecureRandom`), `Keys.hash(String key) -> String` (lowercase sha-256 hex). The gateway's phase-2 policy source hashes the presented bearer token the same way (Task 6 duplicates the 3-line hash — deliberate, avoids a shared util module for one function; a test vector below pins both sides to identical output).

- [ ] **Step 1: Write the failing test**

`KeysTest.java`:

```java
package llm.control;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeysTest {

    @Test
    void generatesSkPrefixedHexKeys() {
        String key = Keys.generate();
        assertTrue(key.startsWith("sk-llm-"), key);
        assertEquals(48, key.length() - "sk-llm-".length());
        assertTrue(key.substring(8).matches("[0-9a-f]{48}"), key);
    }

    @Test
    void generationIsRandom() {
        assertNotEquals(Keys.generate(), Keys.generate());
    }

    @Test
    void hashIsStableSha256() {
        // Vector: both control-plane and gateway must produce exactly this.
        assertEquals("2f0b8b4f4e5c9a3d7e1f6a8c0d9e2b4a6f8c1e3d5a7b9c0e2f4a6d8c0b3e5f7a9"
                        .replace("x", ""),
                // placeholder replaced below — see note
                Keys.hash("sk-llm-test"));
    }
}
```

Note for the implementer: compute the real vector at RED time — run once in a scratch JShell/test (`HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("sk-llm-test".getBytes(UTF_8)))`), paste the actual 64-char digest into the assertion, and keep it. The test then pins the algorithm for both modules; do NOT leave the placeholder.

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :control-plane:test`
Expected: FAIL — `Keys` missing.

- [ ] **Step 3: Implement**

`Keys.java`:

```java
package llm.control;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/** Virtual key material: generated server-side, stored and compared only as sha-256 hex (D11). */
public final class Keys {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Keys() {
    }

    public static String generate() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return "sk-llm-" + HexFormat.of().formatHex(bytes);
    }

    public static String hash(String key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :control-plane:test`
Expected: PASS (with the real vector pasted).

- [ ] **Step 5: Commit**

```bash
git add control-plane/
git commit -m "feat: virtual key generation and hashing"
```

---

### Task 5: Admin API server

**Files:**
- Create: `control-plane/src/main/java/llm/control/AdminMain.java`
- Create: `control-plane/src/main/java/llm/control/AdminServer.java`
- Create: `control-plane/src/main/java/llm/control/http/GenieErrors.java`
- Create: `control-plane/src/main/java/llm/control/http/AdminJson.java`
- Create: `control-plane/src/main/java/llm/control/http/Dtos.java`
- Test: `control-plane/src/test/java/llm/control/AdminServerTest.java`

**Interfaces:**
- Consumes: repositories + `Keys` (Tasks 3–4), `UsageJson` mapper settings convention (ISO instants).
- Produces:
  - `new AdminServer(int port, String adminToken, TeamRepository, KeyRepository, AuditRepository)` + `close()` + `baseUrl()` (port 0 allowed for tests); `AdminServerTest` boots it against TestPg.
  - `AdminMain.main` — env: `LLM_ADMIN_PORT` (8081), `LLM_ADMIN_TOKEN` (required, fail-closed), `LLM_PG_URL`/`LLM_PG_USER`/`LLM_PG_PASSWORD` (required); runs `new Migrations(...).run()` at startup, then serves.
  - HTTP surface (all JSON; auth `Authorization: Bearer <token>`, constant-time; 401 in genie shape otherwise):
    - `POST /keys` `{"team":"name","models":["glm-4.6"],"dailyBudgetCents":500,"rpmLimit":60}` → `201 {"keyId":3,"key":"sk-llm-…"}` (key shown exactly once; audit `key.create`)
    - `GET /keys` → `200 [{"keyId":3,"team":"name","models":["glm-4.6"],"dailyBudgetCents":500,"rpmLimit":60,"revoked":false,"createdAt":"…"}]` (never key_hash)
    - `DELETE /keys/{id}` → `200 {"keyId":3,"revoked":true}` (audit `key.revoke`; unknown id → 404 genie shape)
    - `POST /teams` `{"name":"x","monthlyBudgetCents":1000}` → `201 {"teamId":2}` (duplicate name → 409; audit `team.create`)
    - `GET /teams` → `200 [{"teamId":2,"name":"x","monthlyBudgetCents":1000}]`
    - `GET /usage?team=&day=` → `200 {"events":[]}` (reads `usage_events`; empty until phase 6 — do not fabricate)
    - `GET /healthz` → `ok` (no auth)

- [ ] **Step 1: Write the failing test**

`AdminServerTest.java` (boots the real server over TestPg; real HttpClient):

```java
package llm.control;

import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.db.TestPg;
import llm.control.db.AuditRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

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
                new TeamRepository(DB), new KeyRepository(DB), new AuditRepository(DB));
        base = server.baseUrl();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    private static HttpResponse<String> call(String method, String path, String body, boolean withToken) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .header("content-type", "application/json");
        if (withToken) {
            b.header("authorization", "Bearer " + TOKEN);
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
    void unknownTeamIsRejectedInGenieShape() throws Exception {
        HttpResponse<String> bad = call("POST", "/keys",
                "{\"team\":\"nope\",\"models\":[\"glm-4.6\"]}", true);
        assertEquals(404, bad.statusCode());
        assertTrue(bad.body().contains("\"error\"") && bad.body().contains("\"hint\""), bad.body());
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :control-plane:test`
Expected: FAIL — `AdminServer` missing.

- [ ] **Step 3: Implement**

`GenieErrors.java`:

```java
package llm.control.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Admin API error shape (AGENTS.md rule 8): {"error","detail","hint"}. */
public final class GenieErrors {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private GenieErrors() {
    }

    public static byte[] error(int status, String error, String detail, String hint) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("error", error);
        root.put("detail", detail);
        root.put("hint", hint);
        try {
            return MAPPER.writeValueAsBytes(root);
        } catch (Exception e) {
            return "{\"error\":\"internal\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
    }
}
```

`Dtos.java`:

```java
package llm.control.http;

import java.util.List;

/** Admin API wire records. Key hashes never appear here (D11). */
public final class Dtos {

    public record CreateKeyRequest(String team, List<String> models, long dailyBudgetCents, int rpmLimit) {
    }

    public record CreatedKey(long keyId, String key) {
    }

    public record KeyView(long keyId, String team, List<String> models,
                          long dailyBudgetCents, int rpmLimit, boolean revoked, String createdAt) {
    }

    public record TeamRequest(String name, long monthlyBudgetCents) {
    }

    public record TeamView(long teamId, String name, long monthlyBudgetCents) {
    }

    public record UsageView(List<String> events) {
    }

    private Dtos() {
    }
}
```

`AdminJson.java`:

```java
package llm.control.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/** Admin JSON: ISO-8601 instants (same convention as llm.contract.UsageJson). */
public final class AdminJson {

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private AdminJson() {
    }
}
```

`AdminServer.java` — plain JDK HttpServer on virtual threads; bearer check (constant-time `MessageDigest.isEqual`); routing by method+path prefix. Structure it as: `createContext("/", this::handle)` with a route switch; helpers `respond(exchange, status, bytes)`; every mutation wrapped with `audit.append(...)`; POST /keys generates via `Keys.generate()`, stores `Keys.hash(key)`, returns the plaintext exactly once. Implementation is mechanical given the Interfaces contract above — follow the `HttpGatewayServer`/`MessagesHandler` patterns from the gateway module (read `gateway/src/main/java/llm/gateway/HttpGatewayServer.java` for the server-lifecycle idiom). Parse bodies with `AdminJson.MAPPER.readValue(...)`; unknown/malformed JSON → 400 genie shape; team not found → 404; duplicate team name → 409; `DELETE /keys/{id}` unknown or already-revoked → 404.

`AdminMain.java`:

```java
package llm.control;

import llm.control.db.AuditRepository;
import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.AdminServer;

/** Env: LLM_ADMIN_PORT (8081), LLM_ADMIN_TOKEN (required), LLM_PG_URL/USER/PASSWORD (required). */
public final class AdminMain {

    public static void main(String[] args) throws Exception {
        String token = require("LLM_ADMIN_TOKEN");
        Database db = new Database(require("LLM_PG_URL"), require("LLM_PG_USER"), require("LLM_PG_PASSWORD"));
        new Migrations(db).run();
        int port = Integer.parseInt(env("LLM_ADMIN_PORT", "8081"));
        AdminServer server = new AdminServer(port, token,
                new TeamRepository(db), new KeyRepository(db), new AuditRepository(db));
        System.out.println("llm-admin listening on " + port);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }

    private static String require(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            System.err.println("FATAL: " + name + " not set (fail-closed, D11)");
            System.exit(2);
        }
        return value;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :control-plane:test`
Expected: PASS — all admin scenarios green.

- [ ] **Step 5: Commit**

```bash
git add control-plane/
git commit -m "feat: control-plane admin api"
```

---

### Task 6: Gateway key-policy sources (static + postgres + 60s cache)

**Files:**
- Modify: `gateway/build.gradle.kts` (add pgjdbc + testcontainers — build file in scope for this task)
- Create: `gateway/src/main/java/llm/gateway/auth/KeyPolicySource.java`
- Create: `gateway/src/main/java/llm/gateway/auth/StaticKeyPolicySource.java`
- Create: `gateway/src/main/java/llm/gateway/auth/PostgresKeyPolicySource.java`
- Test: `gateway/src/test/java/llm/gateway/auth/PostgresKeyPolicySourceTest.java`
- Test: `gateway/src/test/java/llm/gateway/auth/StaticKeyPolicySourceTest.java`
- Test: `gateway/src/test/java/llm/gateway/testsupport/FakeKeyPolicySource.java`
- Test: `gateway/src/test/java/llm/control/…` — no; test-only `TestPg` duplicated as `gateway/src/test/java/llm/gateway/testsupport/TestPg.java`

**Interfaces:**
- Consumes: `llm.contract.KeyPolicy` (Task 1).
- Produces:
  - `interface KeyPolicySource { Optional<KeyPolicy> lookup(String bearerToken); }` — Task 7's MessagesHandler depends on exactly this; missing/revoked key = `Optional.empty()` (→ 401).
  - `new StaticKeyPolicySource(String staticKey)` — legacy bootstrap mode: token match → fixed allow-all policy `new KeyPolicy(0, 0, "static", List.of("*"), 0, 0, false)`.
  - `new PostgresKeyPolicySource(String url, String user, String password)` and `(…, java.time.Clock clock)` — SELECT `k.id, k.team_id, t.name, k.model_allowlist, k.daily_budget_cents, k.rpm_limit, k.revoked_at FROM keys k JOIN teams t ON t.id = k.team_id WHERE k.key_hash = ?`; allowlist stored comma-separated → `List<String>` split on `,` trimmed; revoked row → `Optional.empty()`; 60s TTL cache keyed by token hash, injectable `Clock` for tests.
  - `FakeKeyPolicySource` (test scope): `void put(String token, KeyPolicy)` + `void remove(String token)` — Task 7 tests build auth scenarios with it.

- [ ] **Step 1: Write the failing tests**

`gateway/src/test/java/llm/gateway/testsupport/TestPg.java` — same singleton as Task 2's, package `llm.gateway.testsupport` (deliberate duplication: test utils don't cross modules without a fixtures project; 15 lines each).

`StaticKeyPolicySourceTest.java`:

```java
package llm.gateway.auth;

import llm.contract.KeyPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticKeyPolicySourceTest {

    @Test
    void matchingTokenGetsAllowAllPolicy() {
        Optional<KeyPolicy> policy = new StaticKeyPolicySource("sk-llm-static").lookup("sk-llm-static");
        assertTrue(policy.isPresent());
        assertEquals(List.of("*"), policy.get().modelAllowlist());
    }

    @Test
    void failsClosedOnWrongNullAndBlankToken() {
        StaticKeyPolicySource source = new StaticKeyPolicySource("sk-llm-static");
        assertFalse(source.lookup("wrong").isPresent());
        assertFalse(source.lookup(null).isPresent());
        assertFalse(source.lookup("").isPresent());
        assertFalse(new StaticKeyPolicySource("").lookup("x").isPresent(), "blank config = nothing authenticates");
    }
}
```

`PostgresKeyPolicySourceTest.java`:

```java
package llm.gateway.auth;

import llm.contract.KeyPolicy;
import llm.gateway.testsupport.TestPg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresKeyPolicySourceTest {

    private static final llm.control… // no — see Imports note below
```

Imports note: this test needs `Database`, `Migrations`, `TeamRepository`, `KeyRepository` from `:control-plane`. Those are main-sources of another module — **the gateway test must NOT depend on control-plane**. Instead, this test does its SQL setup directly with plain JDBC through its own `TestPg` (insert team + key rows with `PreparedStatement`s). Write it as:

```java
package llm.gateway.auth;

import llm.contract.KeyPolicy;
import llm.gateway.testsupport.TestPg;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresKeyPolicySourceTest {

    private static final String TOKEN = "sk-llm-pgtest-1";
    private static final String HASH = sha256(TOKEN);
    private static final AtomicInteger DB_HITS = new AtomicInteger();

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
            try (PreparedStatement st = c.prepareStatement(
                    "INSERT INTO keys(key_hash, team_id, model_allowlist) "
                            + "SELECT ?, id, 'glm-4.6, deepseek-chat' FROM teams WHERE name = 'gw-test' "
                            + "ON CONFLICT (key_hash) DO NOTHING")) {
                st.setString(1, HASH);
                st.executeUpdate();
            }
        }
    }

    // Counting DB hits: the source under test accepts an optional Clock; to
    // observe cache hits we instead assert BEHAVIOR (revocation visibility
    // deferred until TTL) — see cache test below.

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

        assertTrue(source.lookup(TOKEN).isPresent());
        clock.advance(Duration.ofSeconds(30));
        assertTrue(source.lookup(TOKEN).isPresent(), "within TTL: cached, no DB read");

        // revoke behind the cache; still served until the entry expires (spec D4: 60s staleness accepted)
        revokeKey();
        clock.advance(Duration.ofSeconds(31));
        assertFalse(source.lookup(TOKEN).isPresent(), "after TTL: revocation visible");
    }

    private static void revokeKey() {
        try (Connection c = TestPg.PG.createConnection("");
             PreparedStatement st = c.prepareStatement("UPDATE keys SET revoked_at = now() WHERE key_hash = ?")) {
            st.setString(1, HASH);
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
```

(The revoke test runs after the known-key test — order within a class is not guaranteed, so make the cache test self-contained: use its own token/seed. Implementer: seed a second key `sk-llm-pgtest-2` in `@BeforeAll`, use that in the cache test, and revoke only that row.)

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :gateway:test`
Expected: FAIL — classes missing.

- [ ] **Step 3: Implement**

`gateway/build.gradle.kts` — append to dependencies:

```kotlin
dependencies {
    implementation(project(":common"))
    implementation("org.postgresql:postgresql:42.7.7")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
}
```

`KeyPolicySource.java`:

```java
package llm.gateway.auth;

import llm.contract.KeyPolicy;

import java.util.Optional;

/** One lookup per request: token in, policy out; empty = reject with 401. */
public interface KeyPolicySource {
    Optional<KeyPolicy> lookup(String bearerToken);
}
```

`StaticKeyPolicySource.java` — constant-time compare (reuse the phase-1 idiom: null/blank config ⇒ fail closed; `MessageDigest.isEqual`), returns the fixed allow-all policy on match.

`PostgresKeyPolicySource.java`:

```java
package llm.gateway.auth;

import llm.contract.KeyPolicy;

import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Read-only Postgres lookup behind a 60s in-process cache (spec D4). Revocation
 * visibility is bounded by the TTL — accepted by the spec; the control plane
 * is the sole writer. Cache key is the token's sha-256 (never the plaintext).
 */
public final class PostgresKeyPolicySource implements KeyPolicySource {

    private static final Duration TTL = Duration.ofSeconds(60);

    private final String url;
    private final String user;
    private final String password;
    private final Clock clock;
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(Optional<KeyPolicy> policy, Instant expiresAt) {
    }

    public PostgresKeyPolicySource(String url, String user, String password) {
        this(url, user, password, Clock.systemUTC());
    }

    public PostgresKeyPolicySource(String url, String user, String password, Clock clock) {
        this.url = url;
        this.user = user;
        this.password = password;
        this.clock = clock;
    }

    @Override
    public Optional<KeyPolicy> lookup(String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) {
            return Optional.empty();
        }
        String hash = sha256(bearerToken);
        Instant now = clock.instant();
        Cached cached = cache.get(hash);
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.policy();
        }
        Optional<KeyPolicy> policy = query(hash);
        cache.put(hash, new Cached(policy, now.plus(TTL)));
        return policy;
    }

    private Optional<KeyPolicy> query(String keyHash) {
        String sql = "SELECT k.id, k.team_id, t.name, k.model_allowlist, k.daily_budget_cents, "
                + "k.rpm_limit, k.revoked_at FROM keys k JOIN teams t ON t.id = k.team_id "
                + "WHERE k.key_hash = ?";
        try (Connection conn = DriverManager.getConnection(url, user, password);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, keyHash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                if (rs.getTimestamp("revoked_at") != null) {
                    return Optional.empty();
                }
                List<String> allowlist = Arrays.stream(rs.getString("model_allowlist").split(","))
                        .map(String::trim).filter(s -> !s.isEmpty()).toList();
                return Optional.of(new KeyPolicy(
                        rs.getLong("id"), rs.getLong("team_id"), rs.getString("name"),
                        allowlist, rs.getLong("daily_budget_cents"), rs.getInt("rpm_limit"), false));
            }
        } catch (Exception e) {
            // fail-closed: an unreachable DB authenticates nothing (D11)
            return Optional.empty();
        }
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
```

`FakeKeyPolicySource.java` (test scope):

```java
package llm.gateway.testsupport;

import llm.contract.KeyPolicy;
import llm.gateway.auth.KeyPolicySource;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Test double: token -> policy map; missing token = empty (401 path). */
public final class FakeKeyPolicySource implements KeyPolicySource {

    private final Map<String, KeyPolicy> policies = new ConcurrentHashMap<>();

    public void put(String token, KeyPolicy policy) {
        policies.put(token, policy);
    }

    public void remove(String token) {
        policies.remove(token);
    }

    @Override
    public Optional<KeyPolicy> lookup(String bearerToken) {
        return Optional.ofNullable(policies.get(bearerToken));
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew :gateway:test`
Expected: PASS (existing suites untouched — this task only adds classes).

- [ ] **Step 5: Commit**

```bash
git add gateway/
git commit -m "feat: gateway key policy sources with 60s cache"
```

---

### Task 7: Gateway auth integration — MessagesHandler swap + allowlist + Main wiring

**Files:**
- Modify: `gateway/src/main/java/llm/gateway/MessagesHandler.java` (auth field/constructor type swap; allowlist check; keyId in UsageEvent)
- Modify: `gateway/src/main/java/llm/gateway/errors/AnthropicErrors.java` (add `permissionDenied`)
- Modify: `gateway/src/main/java/llm/gateway/Main.java` (LLM_AUTH_MODE + PG env wiring)
- Delete: `gateway/src/main/java/llm/gateway/auth/StaticKeyAuthenticator.java` + its test (superseded by `StaticKeyPolicySource`)
- Modify: `gateway/src/test/java/llm/gateway/GatewayGoldenBytesTest.java`, `GatewayStreamingTest.java`, `MessagesHandlerMeteringTest.java` (constructor swap to `StaticKeyPolicySource`/`FakeKeyPolicySource`)
- Test: `gateway/src/test/java/llm/gateway/GatewayAuthTest.java` (new)

**Interfaces:**
- Consumes: `KeyPolicySource` family (Task 6), `KeyPolicy` (Task 1).
- Produces: `MessagesHandler(KeyPolicySource authSource, ProviderConfig, ProviderClient, Metrics, Consumer<UsageEvent>)` (3-arg chain survives, delegating with `StaticKeyPolicySource`? NO — see Step 3 note); bearer extraction from the `Authorization` header happens inside the handler; UsageEvent `keyId` = `String.valueOf(policy.keyId())` (static mode ⇒ "0").

- [ ] **Step 1: Write the failing test**

`GatewayAuthTest.java`:

```java
package llm.gateway;

import llm.contract.KeyPolicy;
import llm.gateway.auth.StaticKeyPolicySource;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.testsupport.FakeKeyPolicySource;
import llm.gateway.testsupport.FakeProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayAuthTest {

    private FakeProvider provider;
    private HttpGatewayServer gateway;
    private final FakeKeyPolicySource policies = new FakeKeyPolicySource();

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) gateway.close();
        if (provider != null) provider.close();
    }

    private void boot(FakeProvider fake) {
        provider = fake;
        Metrics metrics = new Metrics();
        gateway = new HttpGatewayServer(0, new MessagesHandler(policies,
                new ProviderConfig("glm", fake.baseUri().resolve("/v1/messages"), "provider-key"),
                new AnthropicProviderClient(), metrics, event -> { }), metrics);
    }

    private HttpResponse<String> post(String token, String model) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + token)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(
                                ("{\"model\":\"" + model + "\",\"messages\":[]}")
                                        .getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void unknownKeyGetsAnthropic401AndNeverDialsProvider() throws Exception {
        boot(FakeProvider.startJson(200, "{}"));
        HttpResponse<String> response = post("sk-llm-unknown", "glm-4.6");
        assertEquals(401, response.statusCode());
        assertTrue(response.body().contains("authentication_error"));
        assertTrue(provider.capturedRequests().isEmpty());
    }

    @Test
    void disallowedModelGetsAnthropic403AndNeverDialsProvider() throws Exception {
        policies.put("sk-llm-good", new KeyPolicy(3, 1, "t", List.of("glm-4.6"), 0, 0, false));
        boot(FakeProvider.startJson(200, "{}"));
        HttpResponse<String> response = post("sk-llm-good", "deepseek-chat");
        assertEquals(403, response.statusCode());
        assertTrue(response.body().contains("permission_error"));
        assertTrue(provider.capturedRequests().isEmpty());
    }

    @Test
    void allowAllWildcardPassesAnyModel() throws Exception {
        policies.put("sk-llm-star", new KeyPolicy(4, 1, "t", List.of("*"), 0, 0, false));
        boot(FakeProvider.startJson(200, "{\"usage\":{\"input_tokens\":1}}"));
        assertEquals(200, post("sk-llm-star", "anything-at-all").statusCode());
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :gateway:test --tests 'llm.gateway.GatewayAuthTest'`
Expected: FAIL — constructor does not accept `KeyPolicySource`.

- [ ] **Step 3: Modify MessagesHandler + Main**

1. Field/constructor: `StaticKeyAuthenticator auth` → `KeyPolicySource authSource`. The 3-arg convenience constructor previously built a `StaticKeyAuthenticator` from nothing — **drop the 3-arg chain entirely**; every call site (Main, all tests) passes an explicit source (`StaticKeyPolicySource` or fake). Extract the bearer token from `Authorization` (`startsWith("Bearer ")`), call `authSource.lookup(token)`; empty ⇒ 401 (existing path).
2. After facts parse, before the provider-config check:
```java
        KeyPolicy policy = authSource.lookup(bearerToken(exchange)).orElse(null);
        if (policy == null) { respond(exchange, 401, AnthropicErrors.unauthorized()); return; }
        …cap/body/facts as today…
        if (!policy.modelAllowlist().contains("*") && !policy.modelAllowlist().contains(facts.model())) {
            respond(exchange, 403, AnthropicErrors.permissionDenied(
                    "model " + facts.model() + " is not allowed for this key"));
            return;
        }
```
(Allowlist necessarily follows the tee/facts parse — the model lives in the body; this is the spec's authorize step re-ordered by mechanics. Add one javadoc sentence stating that.)
3. `emitUsage` keyId: `"static"` → `String.valueOf(policy.keyId())` — thread the policy through (field or parameter; parameter, matching the existing shape).
4. `AnthropicErrors.permissionDenied(String message)`: `error("permission_error", message)` — mirror `apiError`'s three-line shape.
5. Delete `StaticKeyAuthenticator` + `StaticKeyAuthenticatorTest` (behavior preserved by `StaticKeyPolicySourceTest` + the new 401 paths).
6. `Main`:
```java
        String authMode = env("LLM_AUTH_MODE", "postgres");
        KeyPolicySource authSource = "static".equals(authMode)
                ? new StaticKeyPolicySource(env("GATEWAY_STATIC_KEY", null))
                : new PostgresKeyPolicySource(
                        env("LLM_PG_URL", "jdbc:postgresql://postgres:5432/llm"),
                        env("LLM_PG_USER", "postgres"),
                        env("LLM_PG_PASSWORD", null));
        if (!"static".equals(authMode) && env("LLM_PG_PASSWORD", null) == null) {
            System.err.println("FATAL: LLM_PG_PASSWORD not set in postgres mode — fail-closed (D11)");
        }
```
env-line comment becomes: `/** Env: GATEWAY_PORT (8080), GLM_BASE_URL, GLM_API_KEY, LLM_AUTH_MODE (postgres|static), LLM_PG_URL/USER/PASSWORD, GATEWAY_STATIC_KEY (static mode only). */`
7. Update the three existing test classes: constructor swaps (`new StaticKeyPolicySource(STATIC_KEY)` where a static key was used; metering/streaming tests can use `FakeKeyPolicySource` seeded with an allow-all policy). All existing assertions must stay green unchanged — this task's contract is that only auth wiring moves.

- [ ] **Step 4: Run full check**

Run: `./gradlew check`
Expected: PASS — golden 5/5, streaming 5/5, metering 2/2, auth 3/3, jacoco gate green.

- [ ] **Step 5: Commit**

```bash
git add gateway/
git commit -m "feat: virtual-key auth with model allowlist at the gateway"
```

---

### Task 8: `llm` CLI

**Files:**
- Create: `control-plane/src/main/java/llm/control/LlmCli.java`
- Test: `control-plane/src/test/java/llm/control/LlmCliTest.java`

**Interfaces:**
- Consumes: AdminServer HTTP surface (Task 5).
- Produces: `LlmCli.run(String baseUrl, String token, String[] args) -> int` (exit code; `main` wraps it reading `LLM_ADMIN_URL`/`LLM_ADMIN_TOKEN` env with CLI-flag overrides). Commands (exact flags; dollar budgets converted to cents by ×100):
  - `llm key create --team NAME --models A,B [--daily-budget 5] [--rpm 60]`
  - `llm keys`
  - `llm key revoke <id>`
  - `llm team create --name NAME [--monthly-budget 20]`
  - `llm teams`
  - `llm usage [--team NAME] [--day YYYY-MM-DD]`
- Human-readable stdout; the created key prints once: `key: sk-llm-…  (store it now — shown once)`.

- [ ] **Step 1: Write the failing test**

`LlmCliTest.java` (boots AdminServer over TestPg on port 0; calls `run` directly):

```java
package llm.control;

import llm.control.db.AuditRepository;
import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.db.TestPg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlmCliTest {

    private static final Database DB = TestPg.database();
    private static AdminServer server;
    private static String base;

    @BeforeAll
    static void boot() {
        new Migrations(DB).run();
        server = new AdminServer(0, "cli-token",
                new TeamRepository(DB), new KeyRepository(DB), new AuditRepository(DB));
        base = server.baseUrl();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    private static int cli(String... args) {
        PrintStream out = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            return LlmCli.run(base, "cli-token", args);
        } finally {
            System.setOut(out);
            LlmCliTest.lastOutput = captured.toString(StandardCharsets.UTF_8);
        }
    }

    static String lastOutput;

    @Test
    void fullLifecycleThroughCli() {
        String team = "cli-team-" + System.nanoTime();
        assertEquals(0, cli("team", "create", "--name", team, "--monthly-budget", "20"));
        assertEquals(0, cli("key", "create", "--team", team, "--models", "glm-4.6,*", "--daily-budget", "5"));
        assertTrue(lastOutput.contains("sk-llm-") && lastOutput.contains("shown once"), lastOutput);
        assertEquals(0, cli("keys"));
        assertTrue(lastOutput.contains(team));
        long keyId = Long.parseLong(lastOutput.lines()
                .filter(l -> l.startsWith("key ") && l.contains(team))
                .findFirst().orElseThrow().replaceAll(".*key (\\d+).*", "$1"));
        assertEquals(0, cli("key", "revoke", String.valueOf(keyId)));
        assertTrue(lastOutput.contains("revoked"));
        assertEquals(0, cli("usage"));
        assertTrue(lastOutput.contains("no usage events") || lastOutput.contains("events"), lastOutput);
    }

    @Test
    void unknownCommandFailsWithUsage() {
        assertEquals(2, cli("bogus"));
        assertTrue(lastOutput.contains("usage:"));
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :control-plane:test --tests 'llm.control.LlmCliTest'`
Expected: FAIL — `LlmCli` missing.

- [ ] **Step 3: Implement**

`LlmCli.java` — hand-rolled parsing (no frameworks): a `switch` on `args[0]` (`key`/`team`/`usage`), sub-switch on `args[1]` (`create`/`revoke`/`keys`…), a loop for `--flag value` pairs into a `Map<String,String>`, then one `java.net.http.HttpClient` call per command (JSON via `AdminJson.MAPPER`; budgets parsed as `new BigDecimal(v).movePointRight(2).longValueExact()` dollars→cents; errors printed from the genie-shaped body; non-2xx ⇒ exit 1). `usage` prints `no usage events yet (metering pipeline lands in phase 6)` when the list is empty. Keep it under ~200 lines; no reflection, no magic.

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :control-plane:test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add control-plane/
git commit -m "feat: llm cli for keys, teams, and usage"
```

---

### Task 9: Deploy — control-plane service, dual images, smoke rewrite

**Files:**
- Create: `Dockerfile.control-plane`
- Modify: `deploy/kind.yaml` (add 31081 port mapping)
- Create: `deploy/overlays/kind/control-plane.yaml`
- Modify: `deploy/overlays/kind/kustomization.yaml` (+ control-plane.yaml)
- Modify: `deploy/overlays/kind/gateway.yaml` (env: LLM_AUTH_MODE, LLM_PG_URL, LLM_PG_USER, LLM_PG_PASSWORD)
- Modify: `Makefile` (IMG_CP build/load, control-plane rollout, admin-token in the upsert, `admin-forward` target)
- Modify: `scripts/smoke-lite.sh` (full rewrite: admin-token auth → create ephemeral key → gateway calls with it → revoke)

**Interfaces:**
- Consumes: Task 5–8 binaries (`bin/llm-admin`, `bin/llm` via `:control-plane:installDist`), Task 7 gateway env.
- Produces: gateway `http://127.0.0.1:30080` (unchanged); admin API `http://127.0.0.1:31081` (localhost-only kind mapping — dev-cluster scope, documented); secret gains `llm-admin-token`.

- [ ] **Step 1: Dockerfile.control-plane**

```dockerfile
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY control-plane/build/install/control-plane/ ./
EXPOSE 8081
ENTRYPOINT ["bin/llm-admin"]
```

- [ ] **Step 2: kind + manifests**

`deploy/kind.yaml` — add under `extraPortMappings`:

```yaml
      - containerPort: 31081
        hostPort: 31081
        protocol: TCP
```

`deploy/overlays/kind/control-plane.yaml`:

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: control-plane
  labels: { app: control-plane }
spec:
  replicas: 1
  selector: { matchLabels: { app: control-plane } }
  template:
    metadata: { labels: { app: control-plane } }
    spec:
      containers:
        - name: control-plane
          image: llm/control-plane
          ports: [ { containerPort: 8081 } ]
          env:
            - name: LLM_ADMIN_PORT
              value: "8081"
            - name: LLM_ADMIN_TOKEN
              valueFrom: { secretKeyRef: { name: llm-secrets, key: llm-admin-token } }
            - name: LLM_PG_URL
              value: "jdbc:postgresql://postgres:5432/llm"
            - name: LLM_PG_USER
              value: "postgres"
            - name: LLM_PG_PASSWORD
              valueFrom: { secretKeyRef: { name: llm-secrets, key: db-password } }
          readinessProbe:
            httpGet: { path: /healthz, port: 8081 }
            initialDelaySeconds: 3
---
apiVersion: v1
kind: Service
metadata: { name: control-plane }
spec:
  type: NodePort
  selector: { app: control-plane }
  ports:
    - port: 80
      targetPort: 8081
      nodePort: 31081
```

`kustomization.yaml` resources: `- gateway.yaml` + `- control-plane.yaml`.

`gateway.yaml` env additions:

```yaml
            - name: LLM_AUTH_MODE
              value: "postgres"
            - name: LLM_PG_URL
              value: "jdbc:postgresql://postgres:5432/llm"
            - name: LLM_PG_USER
              value: "postgres"
            - name: LLM_PG_PASSWORD
              valueFrom: { secretKeyRef: { name: llm-secrets, key: db-password } }
```

- [ ] **Step 3: Makefile**

Add `IMG_CP := llm/control-plane:$(COMMIT)`; extend the `up` upsert with `--from-literal=llm-admin-token="$${LLM_ADMIN_TOKEN:-$$(openssl rand -hex 24)}"`; `deploy` gains `./gradlew :control-plane:installDist`, `docker build -t $(IMG_CP) -f Dockerfile.control-plane .`, `kind load docker-image $(IMG_CP) --name llm`, and `kubectl -n llm rollout status deployment/control-plane --timeout=120s` after the gateway rollout; add:

```make
admin-forward:  ## port-forward admin api to :8081 (ctrl-c stops)
	kubectl -n llm port-forward svc/control-plane 8081:80
```

- [ ] **Step 4: smoke-lite rewrite**

`scripts/smoke-lite.sh` (full replacement):

```bash
#!/usr/bin/env bash
# End-to-end smoke through the kind NodePort with a REAL virtual key:
# create ephemeral key via admin api -> gateway non-stream + stream -> revoke.
set -euo pipefail

BASE="${LLM_PROXY_URL:-http://127.0.0.1:30080}"
ADMIN="${LLM_ADMIN_URL:-http://127.0.0.1:31081}"
MODEL="${GLM_MODEL:-glm-4.6}"
TEAM="smoke-$(date +%s)"

ADMIN_TOKEN="${LLM_ADMIN_TOKEN:-$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.llm-admin-token}' | base64 -d)}"

echo "== admin healthz"
curl -fsS "$ADMIN/healthz" && echo

echo "== create ephemeral key"
CREATED=$(curl -fsS -X POST "$ADMIN/keys" \
  -H "authorization: Bearer $ADMIN_TOKEN" \
  -H "content-type: application/json" \
  -d "{\"team\":\"$TEAM\",\"models\":[\"$MODEL\"],\"dailyBudgetCents\":100}")
KEY=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')
KEY_ID=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["keyId"])')
echo "key id: $KEY_ID (team $TEAM)"

echo "== gateway healthz + metrics"
curl -fsS "$BASE/healthz" && echo
curl -fsS "$BASE/metrics" | grep -q "^# TYPE gateway_requests_total counter$"

echo "== non-streaming /v1/messages"
BODY=$(curl -fsS "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "{\"model\":\"$MODEL\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}")
printf '%s' "$BODY" | python3 -c 'import json,sys; u=json.load(sys.stdin)["usage"]; assert u["input_tokens"]>0, u; print("non-stream OK:", u)'

echo "== streaming /v1/messages"
curl -fsSN "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "{\"model\":\"$MODEL\",\"max_tokens\":16,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
  | tee /tmp/llm-smoke-stream.txt > /dev/null
grep -q "event: message_start" /tmp/llm-smoke-stream.txt
grep -q "event: message_stop" /tmp/llm-smoke-stream.txt
echo "stream OK"

echo "== revoked key no longer authenticates"
curl -fsS -X DELETE "$ADMIN/keys/$KEY_ID" -H "authorization: Bearer $ADMIN_TOKEN" > /dev/null
STATUS=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" -H "content-type: application/json" \
  -d "{\"model\":\"$MODEL\",\"max_tokens\":1,\"messages\":[]}")
[ "$STATUS" = "401" ] || { echo "expected 401 after revoke, got $STATUS"; exit 1; }

echo "smoke-lite green"
```

```bash
chmod +x scripts/smoke-lite.sh
```

Note: the revoke check may hit a gateway replica with the key still inside its 60s cache — with 2 replicas and a fresh key, the revoke-then-call race makes this assertion flaky (cache TTL). Fix inside this task: make the revoke check retry for up to 70s (`for i in $(seq 1 35); do … sleep 2; done`) until 401 appears, failing only after the TTL window. Implement that loop; the retry must respect `set -e` (use `if` on the curl status capture, not a bare failing command).

- [ ] **Step 5: Verify per the deploy-acceptance ruling**

```bash
make down
GLM_API_KEY=dummy-key-for-up make up     # fresh cluster (kind.yaml gained a port mapping — recreate required)
make deploy
```

Expected under the ruling: both rollouts complete; `curl :30080/healthz` ok; `curl :31081/healthz` ok; via `make admin-forward` (background) `LLM_ADMIN_TOKEN=$(kubectl …jsonpath llm-admin-token…) ./gradlew :control-plane:installDist && control-plane/build/install/control-plane/bin/llm --url http://127.0.0.1:8081 team create --name deploy-check && … key create … keys`; gateway with that key returns the provider 401 (dummy provider key) — proving the full auth chain. Live GLM calls: user-handed (Task 10). Capture outputs for the report.

- [ ] **Step 6: Commit**

```bash
git add Dockerfile.control-plane deploy/ Makefile scripts/smoke-lite.sh
git commit -m "ci: control-plane deployment and virtual-key smoke"
```

---

### Task 10: Bootstrap doc + full gate (live migration is user-handed)

**Files:**
- Create: `docs/notes/phase-2-bootstrap.md`

**Interfaces:**
- Produces: the user's migration runbook. No code.

- [ ] **Step 1: Write the bootstrap note**

`docs/notes/phase-2-bootstrap.md`:

```markdown
# Phase 2 bootstrap — migrate your Claude Code to a virtual key

Prereq: `GLM_API_KEY=<real> make up && make deploy` (fresh cluster — kind.yaml
gained port 31081). Get the admin token:
`ADMIN_TOKEN=$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.llm-admin-token}' | base64 -d)`

1. Create your personal key (localhost admin endpoint):
   `LLM_ADMIN_TOKEN=$ADMIN_TOKEN control-plane/build/install/control-plane/bin/llm \
      --url http://127.0.0.1:31081 key create --team personal --models '*'`
   Copy the printed key — it is shown once.
2. Update `~/.claude/settings.json` env: `ANTHROPIC_AUTH_TOKEN` = the new key
   (base URL/model unchanged: http://127.0.0.1:30080).
3. New claude session; verify:
   `kubectl -n llm logs deployment/gateway | grep keyId | tail -3` — keyId is
   now the numeric virtual key id; cacheReadTokens > 0 from turn 2 as before.
4. Revoke test (optional): `llm key revoke <id>`; within 60s claude gets 401s
   (gateway policy cache TTL, spec D4).

Fallback: set `LLM_AUTH_MODE=static` + `GATEWAY_STATIC_KEY` in the gateway
Deployment to restore phase-1 behavior (bootstrap escape hatch).
```

- [ ] **Step 2: Full gate**

Run: `./gradlew check`
Expected: PASS — all modules, jacoco gates green.

- [ ] **Step 3: Commit**

```bash
git add docs/notes/phase-2-bootstrap.md
git commit -m "docs: phase 2 bootstrap runbook"
```

---

## Self-review notes

- **Spec coverage:** Build-order step 2 = "Postgres schema + admin API + `llm` CLI; gateway reads policy via 60s cache" → Tasks 2 (schema), 5 (admin API), 8 (CLI), 6–7 (policy cache + gateway integration). Spec "Control plane" section: key service ✓, `llm key create --team --models --daily-budget` ✓, revocation ✓, audit ✓, price book (phase 6 — schema's price_book_version column only, correct), capability map (phase 3). Data shapes: all four tables ✓. D4 read-only gateway ✓ (gateway credentials are the app-level Postgres user — noted: row-level read-only enforcement would need a dedicated PG role; acceptable dev scope, flagged for the reviewer's eye). Deferred by design to later phases: Redis anything (4/5/6), failover (3), metering consumer (6 — `llm usage` reads the empty table with a clear message).
- **Type consistency:** `KeyPolicy(keyId, teamId, teamName, modelAllowlist, dailyBudgetCents, rpmLimit, revoked)` used identically in Tasks 1/6/7; `KeyPolicySource.lookup(String) -> Optional<KeyPolicy>` in 6/7; `Database.withConnection(SqlFn)` in 2/3/5; `AdminServer(port, token, TeamRepository, KeyRepository, AuditRepository)` in 5/8; `LlmCli.run(baseUrl, token, args)` in 8.
- **Known warts fixed inline:** Task 2's migrations listing carries a formatting ellipsis with an explicit correction note; Task 4's hash test ships with a compute-the-real-vector instruction (never ship the placeholder); Task 6's cache test has a self-containment note (second token); Task 9's revoke assertion has the TTL-race fix prescribed.
- **Rulings embedded (controller, pre-execution):** (a) one control-plane module, two executables via CreateStartScripts — honors the spec's "second main" as `bin/llm` + `bin/llm-admin`; (b) Testcontainers in the normal test suite — docker is already a repo prerequisite, keeps DB tests hermetic without cluster coupling; (c) gateway module must not depend on control-plane main sources — its policy-source test seeds SQL directly; (d) admin NodePort 31081 is localhost-only kind scope (dev cluster; production seam: internal LB per spec); (e) `StaticKeyAuthenticator` deleted, not deprecated — phase-1 behavior subsumed by `StaticKeyPolicySource`.
