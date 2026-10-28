# LLM Proxy Phase 0–1 (Scaffold + Walking Skeleton) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Stand up the repo (3 Gradle modules, genie-style kind deploy) and the walking skeleton: a byte-faithful Anthropic pass-through gateway to GLM with static-key auth, SSE streaming, stdout usage metering, and Prometheus `/metrics` — milestone: Claude Code works through it.

**Architecture:** `gateway` (plain-JDK virtual-thread HTTP server) fronts one provider (GLM's Anthropic-compatible endpoint) behind a `ProviderClient` interface. Request bodies are treated as opaque bytes (golden-bytes tested); a tee'd copy is parsed for `model` / `metadata.user_id` / `stream` and SSE chunks are tee-parsed for usage. Two-service split, Redis enforcement, failover, and the metering pipeline arrive in later phase plans.

**Tech Stack:** Java 25 (JDK 26 toolchain), Gradle Kotlin DSL, Jackson, `com.sun.net.httpserver` + `java.net.http.HttpClient` (virtual threads), JUnit 5, Docker, kind + kustomize, Postgres 16 + Redis 7 (infra base only this phase).

**Spec:** `docs/specs/2026-10-27-llm-proxy-design.md` — decisions D1–D13; this plan implements the Build-order step 1 plus repo scaffolding. Read the spec's "Request path", "Error handling", "Security", and "Testing" sections before starting.

## Global Constraints

- Java: toolchain 26, `options.release = 25`; records + immutability-first; no Spring, no frameworks (spec D3).
- Body fidelity: the forwarded request body must be byte-identical to what arrived (D7). Phase 1 rewrites nothing.
- Northbound errors always Anthropic-shaped: `{"type":"error","error":{"type":"...","message":"..."}}` (spec, Error handling).
- Fail-closed config: missing `GLM_API_KEY` ⇒ gateway refuses to route (502 in Anthropic shape) and logs loudly at startup (D11).
- Secrets only via env / K8s Secret. No key material in manifests, git, logs, or test fixtures (D11).
- No payload logging — usage metadata only (D11).
- Files 200–400 lines typical, 800 hard max; functions <50 lines (AGENTS.md).
- TDD: failing test first, every task; coverage ≥80% enforced by jacoco (`check`), excluding wiring classes (AGENTS.md).
- Commits: `type: description` with types feat/fix/refactor/docs/test/chore/perf/ci. No attribution trailers.
- Dependency pins: Jackson `2.20.0`, JUnit `5.13.4`. If unresolvable in the local repo cache, bump to the latest stable 2.x / 5.x — nothing else changes.
- `make` targets are the interface: `up down deploy smoke-lite test build db-forward`.

---

### Task 1: Repo scaffold — Gradle multi-module, wrapper, AGENTS.md, .gitignore

**Files:**
- Create: `settings.gradle.kts`, `build.gradle.kts`
- Create: `gradle/wrapper/*` (copied from `~/dev/genie-agent/gradle/wrapper/` + `gradlew`, `gradlew.bat` — known-working wrapper for the same toolchain)
- Create: `common/build.gradle.kts`, `gateway/build.gradle.kts`, `control-plane/build.gradle.kts`
- Modify: `.gitignore` (add Gradle/IDE entries)
- Modify: `AGENTS.md` (rewrite for llm-proxy — current content is genie-agent's)
- Test: none yet (scaffold); verification is the build itself

**Interfaces:**
- Produces: Gradle modules `:common`, `:gateway`, `:control-plane` that later tasks add sources to; jacoco `check` enforcement for all of them.

- [ ] **Step 1: Write settings + root build**

`settings.gradle.kts`:

```kotlin
rootProject.name = "llm-proxy"
include("common", "gateway", "control-plane")
```

`build.gradle.kts`:

```kotlin
plugins { base }

subprojects {
    apply(plugin = "java")
    apply(plugin = "jacoco")

    group = "dev.llm"
    version = "0.1.0"

    repositories { mavenCentral() }

    java { toolchain { languageVersion = JavaLanguageVersion.of(26) } }
    tasks.withType<JavaCompile>().configureEach { options.release = 25 }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }

    dependencies {
        val jacksonVersion = "2.20.0"
        "implementation"("com.fasterxml.jackson.core:jackson-databind:$jacksonVersion")
        "implementation"("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:$jacksonVersion")
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.13.4")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.jacocoTestCoverageVerification {
        violationRules {
            rule {
                limit { minimum = "0.80".toBigDecimal() }
                // Wiring classes are exercised by make smoke-lite, not unit tests
                excludes = listOf("llm.gateway.Main", "llm.gateway.HttpGatewayServer")
            }
        }
    }
    tasks.check { dependsOn(tasks.jacocoTestCoverageVerification) }
}
```

- [ ] **Step 2: Module build files**

`common/build.gradle.kts` (contracts only):

```kotlin
// No dependencies beyond root: contracts are records + Jackson codecs only.
```

`gateway/build.gradle.kts`:

```kotlin
plugins { application }

application {
    mainClass = "llm.gateway.Main"
    applicationName = "gateway"
}
```

`control-plane/build.gradle.kts` (empty this phase):

```kotlin
// Placeholder module — populated by the phase-2 plan (admin API + metering consumer).
```

- [ ] **Step 3: Copy Gradle wrapper from genie-agent**

```bash
cp -R ~/dev/genie-agent/gradle . && cp ~/dev/genie-agent/gradlew ~/dev/genie-agent/gradlew.bat .
chmod +x gradlew
```

- [ ] **Step 4: Update .gitignore**

Replace `.gitignore` content with:

```
# Claude Code local state
.claude/settings.local.json
.claude/worktrees/

# Agent tooling
.worktrees/
.superpowers/

# Gradle / IDE
.gradle/
build/
.idea/
*.iml
.DS_Store
```

- [ ] **Step 5: Rewrite AGENTS.md for llm-proxy**

Replace `AGENTS.md` content with:

```markdown
# LLM Proxy — Engineering Rules

Any coding agent working in this repo is bound by these rules.

## Ground rules
1. Read `docs/specs/` before changing structure. Decision IDs (D1–D13) in
   `2026-10-27-llm-proxy-design.md` are binding; changing a decision requires
   amending the spec in the same commit.
2. The request body is opaque bytes (D7): the gateway never re-serializes what
   it forwards. Any body transformation is a deliberate, logged code path.

## Module purity
3. `common/` = data contracts only (records + JSON codecs). No logic, no I/O.
4. `gateway/` and `control-plane/` = plain JDK + Jackson. No Spring, no
   frameworks. Virtual threads for concurrency.
5. The two services never call each other on the request path — the contract
   is the Postgres schema + Redis keys (D2).

## Code style
6. Immutability-first: new objects over mutation; records for data.
7. Files 200–400 lines typical, 800 hard max; functions <50 lines.
8. Northbound (client-facing) errors are always Anthropic-shaped; the
   control-plane admin API uses `{"error", "detail", "hint"}`.
9. Comments describe what the code does and why when non-obvious — never a
   task log, and self-contained without opening `docs/specs/`.

## Verification
10. TDD: failing test first; `./gradlew check` green with coverage >= 80%
    (wiring classes excluded).
11. The golden-bytes test (`GatewayGoldenBytesTest`) must stay green on every
    change — it guards prompt-cache byte-fidelity (D7).
12. `make smoke-lite` green through the kind NodePort before claiming "works".

## Security
13. Secrets via env/K8s Secret only; fail-closed on missing config (D11);
    virtual keys hashed at rest; no payload logging; admin mutations audited.

## Hygiene
14. Commits: `type: description` (feat/fix/refactor/docs/test/chore/perf/ci).

## Commands
- `make up` / `make down` — kind cluster + Postgres + Redis
- `make deploy` — image build → kind load → apply → rollout → smoke-lite
- `make test` — all module tests · `make build` — full build
- `./gradlew :gateway:test --tests "llm.gateway.body.*"` — one package
```

- [ ] **Step 6: Verify the build**

Run: `./gradlew projects && ./gradlew check`
Expected: three modules listed; `check` passes (no sources yet; jacoco skips empty).

- [ ] **Step 7: Commit scaffold**

```bash
git add settings.gradle.kts build.gradle.kts gradle/ gradlew gradlew.bat \
        common/ gateway/ control-plane/ .gitignore AGENTS.md CLAUDE.md
git commit -m "chore: scaffold gradle multi-module repo with repo rules"
```

---

### Task 2: `common` — UsageEvent contract

**Files:**
- Create: `common/src/main/java/llm/contract/UsageEvent.java`
- Test: `common/src/test/java/llm/contract/UsageEventTest.java`

**Interfaces:**
- Produces: `record UsageEvent(String keyId, String sessionId, String logicalModel, String providerModel, String provider, long inputTokens, long outputTokens, long cacheCreationTokens, long cacheReadTokens, long ttftMs, long latencyMs, int status, String routeReason, Instant ts)` — later phases (metering consumer, `llm usage`) read exactly these fields; the Redis Streams payload is this record serialized as JSON.

- [ ] **Step 1: Write the failing test**

`UsageEventTest.java`:

```java
package llm.contract;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UsageEventTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void serializesToReadableJsonAndBack() throws Exception {
        UsageEvent event = new UsageEvent(
                "key-1", "session-9", "glm-4.6", "glm-4.6", "glm",
                1200L, 87L, 5000L, 0L,
                412L, 8210L, 200, "home", Instant.parse("2026-10-28T10:15:30Z"));

        String json = mapper.writeValueAsString(event);
        UsageEvent back = mapper.readValue(json, UsageEvent.class);

        assertEquals(event, back);
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :common:test`
Expected: FAIL — "UsageEvent" cannot be resolved.

- [ ] **Step 3: Write the record**

`UsageEvent.java`:

```java
package llm.contract;

import java.time.Instant;

/** One metered provider call. The ledger row (phase 6) mirrors these fields. */
public record UsageEvent(
        String keyId,
        String sessionId,
        String logicalModel,
        String providerModel,
        String provider,
        long inputTokens,
        long outputTokens,
        long cacheCreationTokens,
        long cacheReadTokens,
        long ttftMs,
        long latencyMs,
        int status,
        String routeReason,
        Instant ts) {
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :common:test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add common/
git commit -m "feat: usage event contract"
```

---

### Task 3: Gateway auth + Anthropic error shapes

**Files:**
- Create: `gateway/src/main/java/llm/gateway/errors/AnthropicErrors.java`
- Create: `gateway/src/main/java/llm/gateway/auth/StaticKeyAuthenticator.java`
- Test: `gateway/src/test/java/llm/gateway/errors/AnthropicErrorsTest.java`
- Test: `gateway/src/test/java/llm/gateway/auth/StaticKeyAuthenticatorTest.java`

**Interfaces:**
- Produces:
  - `AnthropicErrors.error(String type, String message) -> byte[]` plus `unauthorized()`, `requestTooLarge()`, `badRequest(String)`, `apiError(String)` — every gateway-originated client-facing error body.
  - `new StaticKeyAuthenticator(String configuredKey)` + `authenticate(String authorizationHeader) -> boolean`; `null` configured key ⇒ fail closed (D11).

- [ ] **Step 1: Write the failing tests**

`AnthropicErrorsTest.java`:

```java
package llm.gateway.errors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AnthropicErrorsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void unauthorizedIsAnthropicShaped() throws Exception {
        JsonNode node = mapper.readTree(AnthropicErrors.unauthorized());
        assertEquals("error", node.get("type").asText());
        assertEquals("authentication_error", node.path("error").get("type").asText());
    }

    @Test
    void requestTooLargeIsAnthropicShaped() throws Exception {
        JsonNode node = mapper.readTree(AnthropicErrors.requestTooLarge());
        assertEquals("request_too_large", node.path("error").get("type").asText());
    }

    @Test
    void apiErrorCarriesMessage() throws Exception {
        JsonNode node = mapper.readTree(AnthropicErrors.apiError("provider unreachable"));
        assertEquals("api_error", node.path("error").get("type").asText());
        assertEquals("provider unreachable", node.path("error").get("message").asText());
    }
}
```

`StaticKeyAuthenticatorTest.java`:

```java
package llm.gateway.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticKeyAuthenticatorTest {

    @Test
    void acceptsExactBearerToken() {
        assertTrue(new StaticKeyAuthenticator("sk-llm-test").authenticate("Bearer sk-llm-test"));
    }

    @Test
    void rejectsWrongTokenWrongSchemeAndMissingHeader() {
        StaticKeyAuthenticator auth = new StaticKeyAuthenticator("sk-llm-test");
        assertFalse(auth.authenticate("Bearer sk-llm-wrong"));
        assertFalse(auth.authenticate("Basic sk-llm-test"));
        assertFalse(auth.authenticate(null));
        assertFalse(auth.authenticate(""));
    }

    @Test
    void failsClosedWhenNoKeyConfigured() {
        assertFalse(new StaticKeyAuthenticator(null).authenticate("Bearer anything"));
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :gateway:test`
Expected: FAIL — classes missing.

- [ ] **Step 3: Implement**

`AnthropicErrors.java`:

```java
package llm.gateway.errors;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.UncheckedIOException;

/**
 * Client-facing error bodies in the Anthropic error shape, so Claude Code's
 * SDK renders them natively (spec: Error handling).
 */
public final class AnthropicErrors {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AnthropicErrors() {
    }

    public static byte[] error(String type, String message) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "error");
        ObjectNode err = root.putObject("error");
        err.put("type", type);
        err.put("message", message);
        try {
            return MAPPER.writeValueAsBytes(root);
        } catch (java.io.IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] unauthorized() {
        return error("authentication_error", "invalid or missing API key");
    }

    public static byte[] requestTooLarge() {
        return error("request_too_large", "request body exceeds the 32MB limit");
    }

    public static byte[] badRequest(String message) {
        return error("invalid_request_error", message);
    }

    public static byte[] apiError(String message) {
        return error("api_error", message);
    }
}
```

`StaticKeyAuthenticator.java`:

```java
package llm.gateway.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Phase-1 stand-in for virtual keys (spec build-order step 2): one static key
 * from the environment, constant-time compared, fail-closed when unconfigured.
 */
public final class StaticKeyAuthenticator {

    private final byte[] expected;

    public StaticKeyAuthenticator(String configuredKey) {
        this.expected = configuredKey == null
                ? null
                : configuredKey.getBytes(StandardCharsets.UTF_8);
    }

    public boolean authenticate(String authorizationHeader) {
        if (expected == null || authorizationHeader == null) {
            return false;
        }
        String bearer = authorizationHeader.startsWith("Bearer ") ? authorizationHeader.substring(7) : "";
        return MessageDigest.isEqual(expected, bearer.getBytes(StandardCharsets.UTF_8));
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew :gateway:test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway/
git commit -m "feat: static key auth and anthropic error shapes"
```

---

### Task 4: Body tee + request facts parser

**Files:**
- Create: `gateway/src/main/java/llm/gateway/body/RequestBodyTee.java`
- Create: `gateway/src/main/java/llm/gateway/body/RequestFacts.java`
- Create: `gateway/src/main/java/llm/gateway/body/RequestFactsParser.java`
- Test: `gateway/src/test/java/llm/gateway/body/RequestBodyTeeTest.java`
- Test: `gateway/src/test/java/llm/gateway/body/RequestFactsParserTest.java`

**Interfaces:**
- Consumes: nothing from earlier tasks.
- Produces:
  - `RequestBodyTee.read(InputStream) -> TeeResult(byte[] body, boolean truncated)`; `MAX_BYTES = 32 * 1024 * 1024`.
  - `record RequestFacts(String model, String userId, boolean stream)`.
  - `RequestFactsParser.parse(byte[] body) -> Optional<RequestFacts>` — empty when the body isn't a JSON object with a `model` field.

- [ ] **Step 1: Write the failing tests**

`RequestBodyTeeTest.java`:

```java
package llm.gateway.body;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestBodyTeeTest {

    @Test
    void returnsExactBytes() throws IOException {
        byte[] payload = "{\"model\":\"glm-4.6\"}".getBytes();
        RequestBodyTee.TeeResult result = RequestBodyTee.read(new ByteArrayInputStream(payload));
        assertArrayEquals(payload, result.body());
        assertFalse(result.truncated());
    }

    @Test
    void flagsBodiesOverTheCapWithoutBufferingThem() throws IOException {
        InputStream overCap = new InputStream() {
            private long sent;

            @Override
            public int read() {
                return ++sent <= RequestBodyTee.MAX_BYTES + 1 ? 'x' : -1;
            }
        };
        RequestBodyTee.TeeResult result = RequestBodyTee.read(overCap);
        assertTrue(result.truncated());
    }
}
```

`RequestFactsParserTest.java`:

```java
package llm.gateway.body;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestFactsParserTest {

    @Test
    void extractsModelUserIdAndStream() {
        String json = """
                {"model":"glm-4.6","stream":true,"max_tokens":1024,
                 "metadata":{"user_id":"user_abc_session_xyz"},
                 "system":[{"type":"text","text":"prefix","cache_control":{"type":"ephemeral"}}],
                 "messages":[{"role":"user","content":"hi"}],
                 "unknown_future_field":{"nested":[1,2,3]}}
                """;
        Optional<RequestFacts> facts = RequestFactsParser.parse(json.getBytes(StandardCharsets.UTF_8));
        assertTrue(facts.isPresent());
        assertEquals("glm-4.6", facts.get().model());
        assertEquals("user_abc_session_xyz", facts.get().userId());
        assertTrue(facts.get().stream());
    }

    @Test
    void streamDefaultsToFalseAndUnknownFieldsAreIgnored() {
        String json = "{\"model\":\"glm-4.6\",\"messages\":[]}";
        RequestFacts facts = RequestFactsParser.parse(json.getBytes(StandardCharsets.UTF_8)).orElseThrow();
        assertEquals(false, facts.stream());
        assertEquals(null, facts.userId());
    }

    @Test
    void emptyWhenBodyIsNotJsonWithAModel() {
        assertTrue(RequestFactsParser.parse("not json".getBytes(StandardCharsets.UTF_8)).isEmpty());
        assertTrue(RequestFactsParser.parse("{\"messages\":[]}".getBytes(StandardCharsets.UTF_8)).isEmpty());
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :gateway:test`
Expected: FAIL — classes missing.

- [ ] **Step 3: Implement**

`RequestBodyTee.java`:

```java
package llm.gateway.body;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads the request body once, enforcing the size cap. The returned bytes are
 * what gets forwarded — the parser works on this copy, never a re-serialization
 * (spec D7).
 */
public final class RequestBodyTee {

    public static final int MAX_BYTES = 32 * 1024 * 1024;

    public record TeeResult(byte[] body, boolean truncated) {
    }

    private RequestBodyTee() {
    }

    public static TeeResult read(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1) {
            if (buffer.size() + n > MAX_BYTES) {
                return new TeeResult(new byte[0], true);
            }
            buffer.write(chunk, 0, n);
        }
        return new TeeResult(buffer.toByteArray(), false);
    }
}
```

`RequestFacts.java`:

```java
package llm.gateway.body;

/** The only three fields the gateway reads from a request body (spec request path step 3). */
public record RequestFacts(String model, String userId, boolean stream) {
}
```

`RequestFactsParser.java`:

```java
package llm.gateway.body;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import java.io.IOException;
import java.util.Optional;

/**
 * Streaming extraction of model / metadata.user_id / stream. Walks tokens
 * without building a tree, so unknown and future fields pass through unnoticed.
 */
public final class RequestFactsParser {

    private static final JsonFactory FACTORY = new JsonFactory();

    private RequestFactsParser() {
    }

    public static Optional<RequestFacts> parse(byte[] body) {
        try (JsonParser parser = FACTORY.createParser(body)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return Optional.empty();
            }
            String model = null;
            String userId = null;
            boolean stream = false;
            boolean haveModel = false;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                parser.nextToken();
                if ("model".equals(field) && parser.currentToken() == JsonToken.VALUE_STRING) {
                    model = parser.getText();
                    haveModel = true;
                } else if ("stream".equals(field) && parser.currentToken() == JsonToken.VALUE_TRUE) {
                    stream = true;
                } else if ("metadata".equals(field) && parser.currentToken() == JsonToken.START_OBJECT) {
                    userId = parseUserId(parser);
                } else {
                    parser.skipChildren();
                }
            }
            return haveModel ? Optional.of(new RequestFacts(model, userId, stream)) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static String parseUserId(JsonParser parser) throws IOException {
        String userId = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = parser.currentName();
            parser.nextToken();
            if ("user_id".equals(field) && parser.currentToken() == JsonToken.VALUE_STRING) {
                userId = parser.getText();
            } else {
                parser.skipChildren();
            }
        }
        return userId;
    }
}
```

Note: `parser.skipChildren()` after a VALUE_STRING/VALUE_TRUE token is a no-op — that is what makes scalar fields safe to fall through this branch.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew :gateway:test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway/
git commit -m "feat: request body tee and facts parser"
```

---

### Task 5: FakeProvider test double

**Files:**
- Test: `gateway/src/test/java/llm/gateway/testsupport/FakeProvider.java`
- Test: `gateway/src/test/java/llm/gateway/testsupport/FakeProviderTest.java`

**Interfaces:**
- Produces (test scope only):
  - `FakeProvider.startJson(int status, String body)` / `FakeProvider.startSse(String... events)` — booted on an ephemeral port.
  - `baseUri() -> URI`, `capturedRequests() -> List<CapturedRequest>`, `close()`.
  - `record CapturedRequest(String method, String path, Map<String, List<String>> headers, byte[] body)`.
  - Used by Tasks 6–9 as the southbound stand-in for GLM. SSE events are written one at a time with a flush between each, so streaming behavior is observable event-by-event.

- [ ] **Step 1: Write the failing self-test**

`FakeProviderTest.java`:

```java
package llm.gateway.testsupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FakeProviderTest {

    private FakeProvider provider;

    @AfterEach
    void stop() {
        if (provider != null) {
            provider.close();
        }
    }

    @Test
    void jsonModeServesBodyAndCapturesRequestBytes() throws Exception {
        provider = FakeProvider.startJson(200, "{\"ok\":true}");
        HttpClient client = HttpClient.newHttpClient();
        byte[] payload = "{\"model\":\"glm-4.6\"}".getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(provider.baseUri().resolve("/v1/messages"))
                        .header("content-type", "application/json")
                        .header("authorization", "Bearer provider-key")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals("{\"ok\":true}", response.body());
        FakeProvider.CapturedRequest captured = provider.capturedRequests().get(0);
        assertEquals("/v1/messages", captured.path());
        assertArrayEquals(payload, captured.body());
        assertTrue(captured.headers().get("Authorization").contains("Bearer provider-key"));
    }

    @Test
    void sseModeServesEventsAsStream() throws Exception {
        provider = FakeProvider.startSse(
                "event: message_start\ndata: {\"type\":\"message_start\"}\n",
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n");
        HttpClient client = HttpClient.newHttpClient();

        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(provider.baseUri().resolve("/v1/messages")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertTrue(response.body().contains("message_start"));
        assertTrue(response.body().contains("message_stop"));
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :gateway:test`
Expected: FAIL — `FakeProvider` missing.

- [ ] **Step 3: Implement the fake**

`FakeProvider.java`:

```java
package llm.gateway.testsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * Canned southbound provider: serves a fixed JSON body or a fixed SSE script,
 * capturing every request verbatim for byte-fidelity assertions. Plays the
 * "provider down" role in later phases by serving 500s.
 */
public final class FakeProvider implements AutoCloseable {

    public record CapturedRequest(String method, String path, Map<String, List<String>> headers, byte[] body) {
    }

    private final HttpServer server;
    private final List<CapturedRequest> captured = new CopyOnWriteArrayList<>();
    private final Responder responder;

    @FunctionalInterface
    private interface Responder {
        void respond(HttpExchange exchange) throws IOException;
    }

    private FakeProvider(HttpServer server, Responder responder) {
        this.server = server;
        this.responder = responder;
    }

    public static FakeProvider startJson(int status, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return start(exchange -> {
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
    }

    public static FakeProvider startSse(String... events) {
        return start(exchange -> {
            exchange.getResponseHeaders().set("content-type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (String event : events) {
                    out.write(event.getBytes(StandardCharsets.UTF_8));
                    out.write('\n');
                    out.flush();
                    Thread.sleep(20);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static FakeProvider start(Responder responder) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeProvider provider = new FakeProvider(server, responder);
            server.createContext("/", provider::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
            return provider;
        } catch (IOException e) {
            throw new IllegalStateException("cannot start fake provider", e);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        captured.add(new CapturedRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders(),
                body));
        responder.respond(exchange);
    }

    public URI baseUri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    public List<CapturedRequest> capturedRequests() {
        return List.copyOf(captured);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :gateway:test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway/
git commit -m "test: canned fake provider double"
```

---

### Task 6: Pass-through request path — server, provider client, golden bytes

**Files:**
- Create: `gateway/src/main/java/llm/gateway/proxy/ProviderClient.java`
- Create: `gateway/src/main/java/llm/gateway/proxy/ProviderResult.java`
- Create: `gateway/src/main/java/llm/gateway/proxy/AnthropicProviderClient.java`
- Create: `gateway/src/main/java/llm/gateway/proxy/ForwardHeaders.java`
- Create: `gateway/src/main/java/llm/gateway/MessagesHandler.java`
- Create: `gateway/src/main/java/llm/gateway/HttpGatewayServer.java`
- Create: `gateway/src/main/java/llm/gateway/Main.java`
- Test: `gateway/src/test/java/llm/gateway/GatewayGoldenBytesTest.java`

**Interfaces:**
- Consumes: `StaticKeyAuthenticator` (Task 3), `RequestBodyTee`/`RequestFactsParser` (Task 4), `FakeProvider` (Task 5).
- Produces:
  - `interface ProviderClient { ProviderResult send(URI endpoint, byte[] body, Map<String, String> forwardHeaders); }`
  - `record ProviderResult(int status, Map<String, List<String>> headers, InputStream body)`
  - `new AnthropicProviderClient()` — JDK HttpClient, connect timeout 5s, request timeout 60s (first-byte semantics with `BodyHandlers.ofInputStream()`), no total stream timeout.
  - `ForwardHeaders.build(Headers requestHeaders) -> Map<String, String>` — strips auth/hop-by-hop, keeps `content-type` + `anthropic-*`.
  - `new MessagesHandler(StaticKeyAuthenticator auth, ProviderConfig config, ProviderClient client)`; `ProviderConfig` is a record `ProviderConfig(String name, URI endpoint, String apiKey)` — created in this task, read from env by `Main`.
  - `new HttpGatewayServer(int port, MessagesHandler messages, Metrics metrics)` — also serves `/healthz` and `/metrics`; port 0 allowed for tests.
  - `Metrics` class — created here with `inc(String...)`/`streamsActive(boolean)`/`render()`; Task 9 extends its use.

- [ ] **Step 1: Write the failing golden-bytes test**

`GatewayGoldenBytesTest.java`:

```java
package llm.gateway;

import llm.gateway.auth.StaticKeyAuthenticator;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.testsupport.FakeProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gating test of spec D7: a request that goes through the full gateway
 * must arrive at the provider byte-identical, with auth swapped and
 * anthropic-version forwarded faithfully.
 */
class GatewayGoldenBytesTest {

    private static final String STATIC_KEY = "sk-llm-golden";

    private FakeProvider provider;
    private HttpGatewayServer gateway;

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) {
            gateway.close();
        }
        if (provider != null) {
            provider.close();
        }
    }

    private void bootGateway(FakeProvider fake) {
        ProviderConfig config = new ProviderConfig("glm", fake.baseUri().resolve("/v1/messages"), "provider-key");
        gateway = new HttpGatewayServer(0,
                new MessagesHandler(new StaticKeyAuthenticator(STATIC_KEY), config, new AnthropicProviderClient()),
                new Metrics());
    }

    @Test
    void forwardedBodyIsByteIdentical() throws Exception {
        // A recorded Claude-Code-shaped request: cache_control breakpoints, nested
        // content blocks, and a field ordering a re-serializer would destroy.
        byte[] recorded = ("""
                {"model":"glm-4.6","stream":false,"max_tokens":64,\
                "metadata":{"user_id":"user_a1_session_b2"},\
                "system":[{"type":"text","text":"You are a coding agent.","cache_control":{"type":"ephemeral"}}],\
                "messages":[{"role":"user","content":[{"type":"text","text":"hello"}]}]}
                """).getBytes(StandardCharsets.UTF_8);
        provider = FakeProvider.startJson(200, "{\"id\":\"msg_1\",\"usage\":{\"input_tokens\":9}}");
        bootGateway(provider);

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .header("content-type", "application/json")
                        .header("anthropic-version", "2023-06-01")
                        .header("anthropic-beta", "context-management-2025-06-27")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(recorded))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, response.statusCode());
        assertArrayEquals(recorded, provider.capturedRequests().get(0).body());
        assertEquals(sha256(recorded), sha256(provider.capturedRequests().get(0).body()));
    }

    @Test
    void swapsAuthorizationAndForwardsAnthropicHeaders() throws Exception {
        byte[] body = "{\"model\":\"glm-4.6\"}".getBytes(StandardCharsets.UTF_8);
        provider = FakeProvider.startJson(200, "{}");
        bootGateway(provider);

        HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .header("anthropic-version", "2023-06-01")
                        .header("anthropic-beta", "context-management-2025-06-27")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        var headers = provider.capturedRequests().get(0).headers();
        // HttpServer's Headers normalizes key case on receipt — look up case-insensitively.
        assertTrue(header(headers, "authorization").contains("Bearer provider-key"));
        assertTrue(header(headers, "anthropic-version").contains("2023-06-01"));
        assertTrue(header(headers, "anthropic-beta").contains("context-management-2025-06-27"));
    }

    private static List<String> header(Map<String, List<String>> headers, String name) {
        return headers.entrySet().stream()
                .filter(e -> e.getKey().equalsIgnoreCase(name))
                .findFirst()
                .map(Map.Entry::getValue)
                .orElse(List.of());
    }

    @Test
    void providerErrorsPassThroughWithStatusAndBody() throws Exception {
        byte[] body = "{\"model\":\"glm-4.6\"}".getBytes(StandardCharsets.UTF_8);
        String providerError = "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"busy\"}}";
        provider = FakeProvider.startJson(529, providerError);
        bootGateway(provider);

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(529, response.statusCode());
        assertArrayEquals(providerError.getBytes(StandardCharsets.UTF_8), response.body());
    }

    @Test
    void rejectsBadKeyWithAnthropicShaped401() throws Exception {
        provider = FakeProvider.startJson(200, "{}");
        bootGateway(provider);

        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer wrong")
                        .POST(HttpRequest.BodyPublishers.ofByteArray("{\"model\":\"x\"}".getBytes()))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(401, response.statusCode());
        assertTrue(new String(response.body(), StandardCharsets.UTF_8).contains("authentication_error"));
        assertTrue(provider.capturedRequests().isEmpty());
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :gateway:test`
Expected: FAIL — `ProviderClient` and friends missing.

- [ ] **Step 3: Implement the pass-through path**

`ProviderClient.java`:

```java
package llm.gateway.proxy;

import java.io.InputStream;
import java.net.URI;
import java.util.Map;

/** Southbound send. The body bytes are opaque (spec D7). */
public interface ProviderClient {

    ProviderResult send(URI endpoint, byte[] body, Map<String, String> forwardHeaders);
}
```

`ProviderResult.java`:

```java
package llm.gateway.proxy;

import java.io.InputStream;
import java.util.Map;
import java.util.List;

public record ProviderResult(int status, Map<String, List<String>> headers, InputStream body) {
}
```

`AnthropicProviderClient.java`:

```java
package llm.gateway.proxy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Bearer-auth forward to an Anthropic-compatible endpoint. Request timeout is
 * 60s: with ofInputStream() the JDK future completes on response headers, so
 * this is a first-byte timeout — streams themselves never time out (spec step 6).
 */
public final class AnthropicProviderClient implements ProviderClient {

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Override
    public ProviderResult send(URI endpoint, byte[] body, Map<String, String> forwardHeaders) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            forwardHeaders.forEach(builder::header);
            HttpResponse<InputStream> response =
                    client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            return new ProviderResult(response.statusCode(), response.headers().map(), response.body());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ProviderUnavailableException("provider unreachable: " + e.getMessage(), e);
        }
    }
}
```

`ProviderUnavailableException.java` (same package):

```java
package llm.gateway.proxy;

public final class ProviderUnavailableException extends RuntimeException {
    public ProviderUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
```

`ForwardHeaders.java`:

```java
package llm.gateway.proxy;

import com.sun.net.httpserver.Headers;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Envelope-only header handling (spec D7): strip auth and hop-by-hop headers,
 * keep content-type and anthropic-* verbatim. The provider key is added by the
 * caller, never copied from the client.
 */
public final class ForwardHeaders {

    private static final Set<String> STRIPPED = Set.of(
            "host", "authorization", "x-api-key", "content-length", "connection",
            "transfer-encoding", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "upgrade", "expect");

    private ForwardHeaders() {
    }

    public static Map<String, String> build(Headers requestHeaders) {
        Map<String, String> forward = new HashMap<>();
        requestHeaders.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            boolean keep = !STRIPPED.contains(lower)
                    && (lower.equals("content-type") || lower.startsWith("anthropic-"));
            if (keep && !values.isEmpty()) {
                forward.put(lower, values.get(0));
            }
        });
        return forward;
    }
}
```

`ProviderConfig.java` (same package):

```java
package llm.gateway.proxy;

import java.net.URI;

/** Single-provider phase-1 config; becomes the model-registry lookup in phase 3. */
public record ProviderConfig(String name, URI endpoint, String apiKey) {
}
```

`Metrics.java` (`gateway/src/main/java/llm/gateway/Metrics.java`):

```java
package llm.gateway;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/** Minimal Prometheus text-format registry — no framework (spec D3). */
public final class Metrics {

    private final ConcurrentHashMap<String, LongAdder> counters = new ConcurrentHashMap<>();
    private final AtomicInteger activeStreams = new AtomicInteger();

    public void request(int status) {
        counters.computeIfAbsent("gateway_requests_total{status=\"" + status + "\"}",
                k -> new LongAdder()).increment();
    }

    public void usageEvent() {
        counters.computeIfAbsent("gateway_usage_events_total", k -> new LongAdder()).increment();
    }

    public void streamsActive(boolean up) {
        activeStreams.addAndGet(up ? 1 : -1);
    }

    public String render() {
        StringBuilder out = new StringBuilder();
        out.append("# TYPE gateway_requests_total counter\n");
        out.append("# TYPE gateway_usage_events_total counter\n");
        new TreeMap<>(counters).forEach((key, adder) ->
                out.append(key).append(' ').append(adder.sum()).append('\n'));
        out.append("# TYPE gateway_streams_active gauge\n")
                .append("gateway_streams_active ").append(activeStreams.get()).append('\n');
        return out.toString();
    }
}
```

`MessagesHandler.java`:

```java
package llm.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import llm.contract.UsageEvent;
import llm.gateway.auth.StaticKeyAuthenticator;
import llm.gateway.body.RequestBodyTee;
import llm.gateway.body.RequestFacts;
import llm.gateway.body.RequestFactsParser;
import llm.gateway.errors.AnthropicErrors;
import llm.gateway.proxy.ForwardHeaders;
import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.ProviderResult;
import llm.gateway.proxy.ProviderUnavailableException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The /v1/messages request path (spec steps 1-9 minus routing/enforcement,
 * which arrive in phases 3-4): authenticate, tee, forward, stream through,
 * emit usage. The forwarded body is the exact byte array that arrived.
 */
public final class MessagesHandler implements HttpHandler {

    private static final int COPY_BUFFER = 8192;
    private static final List<String> RESPONSE_HEADERS_PASSED =
            List.of("content-type", "request-id", "anthropic-version");

    private final StaticKeyAuthenticator auth;
    private final ProviderConfig config;
    private final ProviderClient client;
    private final Consumer<UsageEvent> usageSink;

    public MessagesHandler(StaticKeyAuthenticator auth, ProviderConfig config, ProviderClient client) {
        this(auth, config, client, event -> System.out.println(toJsonLine(event)));
    }

    public MessagesHandler(StaticKeyAuthenticator auth, ProviderConfig config, ProviderClient client,
                           Consumer<UsageEvent> usageSink) {
        this.auth = auth;
        this.config = config;
        this.client = client;
        this.usageSink = usageSink;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!auth.authenticate(exchange.getRequestHeaders().getFirst("Authorization"))) {
            respond(exchange, 401, AnthropicErrors.unauthorized());
            return;
        }
        RequestBodyTee.TeeResult tee;
        try {
            tee = RequestBodyTee.read(exchange.getRequestBody());
        } catch (IOException e) {
            respond(exchange, 400, AnthropicErrors.badRequest("unreadable request body"));
            return;
        }
        if (tee.truncated()) {
            respond(exchange, 413, AnthropicErrors.requestTooLarge());
            return;
        }
        RequestFacts facts = RequestFactsParser.parse(tee.body()).orElse(null);
        if (facts == null) {
            respond(exchange, 400, AnthropicErrors.badRequest("body must be a JSON object with a model field"));
            return;
        }
        if (config.apiKey() == null || config.apiKey().isBlank()) {
            // Fail-closed (D11): a missing provider key is a route refusal, never a silent fallback.
            respond(exchange, 502, AnthropicErrors.apiError("provider not configured: " + config.name()));
            return;
        }

        long start = System.nanoTime();
        long ttftMs = -1;
        int status;
        try {
            Map<String, String> forwardHeaders = new HashMap<>(ForwardHeaders.build(exchange.getRequestHeaders()));
            forwardHeaders.put("authorization", "Bearer " + config.apiKey());
            ProviderResult result = client.send(config.endpoint(), tee.body(), forwardHeaders);
            status = result.status();

            exchange.getResponseHeaders().set("content-type",
                    result.headers().getOrDefault("content-type", List.of("application/json")).get(0));
            result.headers().forEach((name, values) -> {
                if (RESPONSE_HEADERS_PASSED.contains(name.toLowerCase()) && !values.isEmpty()) {
                    exchange.getResponseHeaders().put(name, values);
                }
            });
            exchange.sendResponseHeaders(status, 0);
            try (InputStream in = result.body(); OutputStream out = exchange.getResponseBody()) {
                byte[] chunk = new byte[COPY_BUFFER];
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (ttftMs < 0) {
                        ttftMs = elapsedMs(start);
                    }
                    out.write(chunk, 0, n);
                    out.flush();
                }
            }
        } catch (ProviderUnavailableException e) {
            respond(exchange, 502, AnthropicErrors.apiError("provider unreachable"));
            status = 502;
        }
        emitUsage(facts, status, ttftMs, elapsedMs(start));
    }

    private void emitUsage(RequestFacts facts, int status, long ttftMs, long latencyMs) {
        // Phase 1: token counts arrive with the SSE tee parser (Task 8); zero here.
        UsageEvent event = new UsageEvent(
                "static", sessionId(facts.userId()), facts.model(), facts.model(), config.name(),
                0, 0, 0, 0, ttftMs, latencyMs, status, "home", Instant.now());
        usageSink.accept(event);
    }

    private static String sessionId(String userId) {
        // Claude Code sends user_..._session_...; the session part is the affinity key (D8).
        if (userId == null) {
            return null;
        }
        int idx = userId.indexOf("session_");
        return idx >= 0 ? userId.substring(idx + "session_".length()) : userId;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static String toJsonLine(UsageEvent event) {
        return llm.gateway.UsageJson.serialize(event);
    }
}
```

`UsageJson.java` (`gateway/src/main/java/llm/gateway/UsageJson.java`):

```java
package llm.gateway;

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

`HttpGatewayServer.java`:

```java
package llm.gateway;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/** North-edge server: /v1/messages (proxy), /healthz, /metrics. */
public final class HttpGatewayServer implements AutoCloseable {

    private final HttpServer server;

    public HttpGatewayServer(int port, MessagesHandler messages, Metrics metrics) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/v1/messages", messages);
        server.createContext("/healthz", exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/metrics", exchange -> {
            byte[] body = metrics.render().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
```

`Main.java`:

```java
package llm.gateway;

import llm.gateway.auth.StaticKeyAuthenticator;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;

import java.net.URI;

/** Env: GATEWAY_PORT (8080), GATEWAY_STATIC_KEY, GLM_BASE_URL, GLM_API_KEY. */
public final class Main {

    public static void main(String[] args) throws Exception {
        String apiKey = env("GLM_API_KEY", null);
        if (apiKey == null) {
            System.err.println("FATAL: GLM_API_KEY not set — refusing to route (fail-closed, D11)");
        }
        ProviderConfig config = new ProviderConfig("glm",
                URI.create(env("GLM_BASE_URL", "https://api.z.ai/api/anthropic") + "/v1/messages"),
                apiKey);
        Metrics metrics = new Metrics();
        int port = Integer.parseInt(env("GATEWAY_PORT", "8080"));
        HttpGatewayServer server = new HttpGatewayServer(port,
                new MessagesHandler(new StaticKeyAuthenticator(env("GATEWAY_STATIC_KEY", null)),
                        config, new AnthropicProviderClient()),
                metrics);
        System.out.println("gateway listening on " + port + " -> " + config.endpoint());
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew :gateway:test`
Expected: PASS — all four golden-bytes scenarios green.

- [ ] **Step 5: Commit**

```bash
git add gateway/
git commit -m "feat: byte-faithful pass-through request path with golden bytes test"
```

---

### Task 7: Usage parsers — SSE tee + non-stream JSON

**Files:**
- Create: `gateway/src/main/java/llm/gateway/meter/UsageSnapshot.java`
- Create: `gateway/src/main/java/llm/gateway/meter/SseTeeParser.java`
- Create: `gateway/src/main/java/llm/gateway/meter/JsonUsageParser.java`
- Test: `gateway/src/test/java/llm/gateway/meter/SseTeeParserTest.java`
- Test: `gateway/src/test/java/llm/gateway/meter/JsonUsageParserTest.java`

**Interfaces:**
- Produces:
  - `record UsageSnapshot(long inputTokens, long outputTokens, long cacheCreationTokens, long cacheReadTokens)` — Task 8 feeds this into `UsageEvent`.
  - `new SseTeeParser()` + `feed(byte[] chunk, int len)` + `snapshot()` — stateful across chunk boundaries.
  - `JsonUsageParser.parse(byte[] completeBody) -> UsageSnapshot` — non-streaming responses.

- [ ] **Step 1: Write the failing tests**

`SseTeeParserTest.java`:

```java
package llm.gateway.meter;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SseTeeParserTest {

    private static void feed(SseTeeParser parser, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        parser.feed(bytes, bytes.length);
    }

    @Test
    void accumulatesUsageFromMessageStartAndDelta() {
        SseTeeParser parser = new SseTeeParser();
        feed(parser, "event: message_start\n");
        feed(parser, "data: {\"type\":\"message_start\",\"message\":{\"usage\":");
        feed(parser, "{\"input_tokens\":1200,\"cache_creation_input_tokens\":5000,\"cache_read_input_tokens\":0}}}\n\n");
        feed(parser, "event: message_delta\n");
        feed(parser, "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":87}}\n\n");

        UsageSnapshot snapshot = parser.snapshot();
        assertEquals(1200L, snapshot.inputTokens());
        assertEquals(87L, snapshot.outputTokens());
        assertEquals(5000L, snapshot.cacheCreationTokens());
        assertEquals(0L, snapshot.cacheReadTokens());
    }

    @Test
    void outputTokensAreCumulativeTakeLatest() {
        SseTeeParser parser = new SseTeeParser();
        feed(parser, "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":10}}\n\n");
        feed(parser, "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":42}}\n\n");
        feed(parser, "data: {\"type\":\"message_stop\"}\n\n");

        assertEquals(42L, parser.snapshot().outputTokens());
    }

    @Test
    void ignoresNonDataAndEventLinesAndCrlf() {
        SseTeeParser parser = new SseTeeParser();
        feed(parser, ": keep-alive comment\r\n");
        feed(parser, "event: message_start\r\n");
        feed(parser, "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":5,\"output_tokens\":0}}}\r\n\r\n");

        assertEquals(5L, parser.snapshot().inputTokens());
    }
}
```

`JsonUsageParserTest.java`:

```java
package llm.gateway.meter;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JsonUsageParserTest {

    @Test
    void readsUsageFromCompleteResponseBody() {
        String body = "{\"id\":\"msg_1\",\"usage\":{\"input_tokens\":33,\"output_tokens\":12,"
                + "\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":4400}}";
        UsageSnapshot snapshot = JsonUsageParser.parse(body.getBytes(StandardCharsets.UTF_8));
        assertEquals(33L, snapshot.inputTokens());
        assertEquals(12L, snapshot.outputTokens());
        assertEquals(4400L, snapshot.cacheReadTokens());
    }

    @Test
    void missingUsageYieldsZerosNotFailure() {
        UsageSnapshot snapshot = JsonUsageParser.parse("{\"id\":\"msg_1\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(new UsageSnapshot(0, 0, 0, 0), snapshot);
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :gateway:test`
Expected: FAIL — classes missing.

- [ ] **Step 3: Implement**

`UsageSnapshot.java`:

```java
package llm.gateway.meter;

public record UsageSnapshot(long inputTokens, long outputTokens, long cacheCreationTokens,
                            long cacheReadTokens) {

    public static final UsageSnapshot ZERO = new UsageSnapshot(0, 0, 0, 0);
}
```

`SseTeeParser.java`:

```java
package llm.gateway.meter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Fed raw SSE chunk bytes as they stream past; extracts usage from
 * message_start and message_delta events. Buffers only until a line boundary,
 * so arbitrary chunk splits (including mid-multibyte) are safe: bytes are
 * decoded only as complete lines.
 */
public final class SseTeeParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream();
    private final StringBuilder dataEvent = new StringBuilder();
    private long inputTokens;
    private long outputTokens;
    private long cacheCreationTokens;
    private long cacheReadTokens;

    public void feed(byte[] chunk, int len) {
        for (int i = 0; i < len; i++) {
            int b = chunk[i];
            if (b == '\n') {
                onLine(lineBuffer.toString(StandardCharsets.UTF_8).stripTrailing());
                lineBuffer.reset();
            } else {
                lineBuffer.write(b);
            }
        }
    }

    private void onLine(String line) {
        if (line.isEmpty()) {
            dispatchEvent();
            dataEvent.setLength(0);
            return;
        }
        if (line.startsWith("data:")) {
            dataEvent.append(line, 5, line.length());
        }
        // event:/comment/other lines carry nothing the meter needs
    }

    private void dispatchEvent() {
        if (dataEvent.isEmpty()) {
            return;
        }
        try {
            JsonNode node = MAPPER.readTree(dataEvent.toString());
            String type = node.path("type").asText("");
            if ("message_start".equals(type)) {
                JsonNode usage = node.path("message").path("usage");
                inputTokens = usage.path("input_tokens").asLong(inputTokens);
                cacheCreationTokens = usage.path("cache_creation_input_tokens").asLong(cacheCreationTokens);
                cacheReadTokens = usage.path("cache_read_input_tokens").asLong(cacheReadTokens);
            } else if ("message_delta".equals(type)) {
                outputTokens = node.path("usage").path("output_tokens").asLong(outputTokens);
            }
        } catch (IOException e) {
            // A malformed event must never break the stream passing through
        }
    }

    public UsageSnapshot snapshot() {
        return new UsageSnapshot(inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens);
    }
}
```

`JsonUsageParser.java`:

```java
package llm.gateway.meter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;

/** Usage from a complete non-streaming response body. */
public final class JsonUsageParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonUsageParser() {
    }

    public static UsageSnapshot parse(byte[] completeBody) {
        try {
            JsonNode usage = MAPPER.readTree(completeBody).path("usage");
            if (usage.isMissingNode()) {
                return UsageSnapshot.ZERO;
            }
            return new UsageSnapshot(
                    usage.path("input_tokens").asLong(0),
                    usage.path("output_tokens").asLong(0),
                    usage.path("cache_creation_input_tokens").asLong(0),
                    usage.path("cache_read_input_tokens").asLong(0));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew :gateway:test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway/
git commit -m "feat: sse and json usage tee parsers"
```

---

### Task 8: Wire streaming + usage emission into the request path

**Files:**
- Modify: `gateway/src/main/java/llm/gateway/MessagesHandler.java` (tee the response copy, populate `UsageEvent`, bump metrics)
- Modify: `gateway/src/main/java/llm/gateway/HttpGatewayServer.java` (pass `Metrics` into `MessagesHandler`)
- Test: `gateway/src/test/java/llm/gateway/GatewayStreamingTest.java`

**Interfaces:**
- Consumes: `SseTeeParser` / `JsonUsageParser` / `UsageSnapshot` (Task 7); `UsageEvent` (Task 2).
- Produces: `MessagesHandler` constructor `new MessagesHandler(StaticKeyAuthenticator, ProviderConfig, ProviderClient, Metrics, Consumer<UsageEvent>)` — the sink defaults to a stdout JSON line. Every request ends with exactly one emitted `UsageEvent` (token counts from the tee) and one `metrics.request(status)` increment.

- [ ] **Step 1: Write the failing tests**

`GatewayStreamingTest.java`:

```java
package llm.gateway;

import llm.contract.UsageEvent;
import llm.gateway.auth.StaticKeyAuthenticator;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.testsupport.FakeProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayStreamingTest {

    private static final String STATIC_KEY = "sk-llm-stream";

    private FakeProvider provider;
    private HttpGatewayServer gateway;
    private final List<UsageEvent> events = new ArrayList<>();

    @AfterEach
    void stop() throws IOException {
        if (gateway != null) {
            gateway.close();
        }
        if (provider != null) {
            provider.close();
        }
    }

    private void boot(FakeProvider fake) {
        provider = fake;
        Metrics metrics = new Metrics();
        gateway = new HttpGatewayServer(0, new MessagesHandler(
                new StaticKeyAuthenticator(STATIC_KEY),
                new ProviderConfig("glm", fake.baseUri().resolve("/v1/messages"), "provider-key"),
                new AnthropicProviderClient(),
                metrics,
                events::add), metrics);
    }

    @Test
    void streamsChunksAsTheyArriveAndMetersUsage() throws Exception {
        boot(FakeProvider.startSse(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1200,\"cache_creation_input_tokens\":5000,\"cache_read_input_tokens\":0}}}\n",
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}\n",
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":42}}\n",
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n"));

        HttpResponse<java.io.InputStream> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(
                                ("{\"model\":\"glm-4.6\",\"stream\":true,"
                                        + "\"metadata\":{\"user_id\":\"user_a_session_s7\"},\"messages\":[]}")
                                        .getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());

        assertEquals(200, response.statusCode());
        assertEquals("text/event-stream", response.headers().firstValue("content-type").orElse(""));
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertTrue(reader.readLine().startsWith("event: message_start"));
        }

        assertEquals(1, events.size());
        UsageEvent event = events.get(0);
        assertEquals(1200L, event.inputTokens());
        assertEquals(42L, event.outputTokens());
        assertEquals(5000L, event.cacheCreationTokens());
        assertEquals("s7", event.sessionId());
        assertEquals("glm", event.provider());
        assertEquals("home", event.routeReason());
        assertTrue(event.ttftMs() >= 0);
    }

    @Test
    void nonStreamingResponseMetersUsageFromJsonBody() throws Exception {
        boot(FakeProvider.startJson(200,
                "{\"usage\":{\"input_tokens\":33,\"output_tokens\":12,\"cache_read_input_tokens\":4400}}"));

        HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(gateway.baseUrl() + "/v1/messages"))
                        .header("authorization", "Bearer " + STATIC_KEY)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(
                                "{\"model\":\"glm-4.6\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(1, events.size());
        assertEquals(33L, events.get(0).inputTokens());
        assertEquals(12L, events.get(0).outputTokens());
        assertEquals(4400L, events.get(0).cacheReadTokens());
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :gateway:test`
Expected: FAIL — old constructor arity; usage counts zero.

- [ ] **Step 3: Modify MessagesHandler to tee and meter**

In `MessagesHandler.java`:

1. Add fields `private final Metrics metrics;` and constructor chain:

```java
    public MessagesHandler(StaticKeyAuthenticator auth, ProviderConfig config, ProviderClient client) {
        this(auth, config, client, new Metrics(), event -> System.out.println(UsageJson.serialize(event)));
    }

    public MessagesHandler(StaticKeyAuthenticator auth, ProviderConfig config, ProviderClient client,
                           Metrics metrics, Consumer<UsageEvent> usageSink) {
        this.auth = auth;
        this.config = config;
        this.client = client;
        this.metrics = metrics;
        this.usageSink = usageSink;
    }
```

2. Replace the copy loop inside `handle(...)` so response bytes tee into a parser while streaming:

```java
            exchange.sendResponseHeaders(status, 0);
            boolean stream = facts.stream();
            if (stream) {
                metrics.streamsActive(true);
            }
            SseTeeParser sseTee = new SseTeeParser();
            ByteArrayOutputStream fullBody = stream ? null : new ByteArrayOutputStream();
            try (InputStream in = result.body(); OutputStream out = exchange.getResponseBody()) {
                byte[] chunk = new byte[COPY_BUFFER];
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (ttftMs < 0) {
                        ttftMs = elapsedMs(start);
                    }
                    out.write(chunk, 0, n);
                    out.flush();
                    if (stream) {
                        sseTee.feed(chunk, n);
                    } else {
                        fullBody.write(chunk, 0, n);
                    }
                }
            } finally {
                if (stream) {
                    metrics.streamsActive(false);
                }
            }
            UsageSnapshot snapshot = stream
                    ? sseTee.snapshot()
                    : JsonUsageParser.parse(fullBody.toByteArray());
```

3. Replace `emitUsage(...)` and its call to use the snapshot and metrics:

```java
    private void emitUsage(RequestFacts facts, UsageSnapshot snapshot, int status, long ttftMs,
                           long latencyMs) {
        UsageEvent event = new UsageEvent(
                "static", sessionId(facts.userId()), facts.model(), facts.model(), config.name(),
                snapshot.inputTokens(), snapshot.outputTokens(),
                snapshot.cacheCreationTokens(), snapshot.cacheReadTokens(),
                ttftMs, latencyMs, status, "home", Instant.now());
        usageSink.accept(event);
        metrics.usageEvent();
    }
```

and in `handle(...)`, at the end (also on the error paths — increment `metrics.request(status)` once):

```java
        metrics.request(status);
        emitUsage(facts, snapshotOrZero, status, ttftMs, elapsedMs(start));
```

On the `ProviderUnavailableException` catch path, emit with `UsageSnapshot.ZERO` so the failed call is still metered with its status.

4. Update `HttpGatewayServer` and `Main` to the new constructor (pass the same `Metrics` instance to both server and handler).

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew :gateway:test`
Expected: PASS — streaming and non-streaming metered; golden-bytes tests still green.

- [ ] **Step 5: Commit**

```bash
git add gateway/
git commit -m "feat: stream-through with sse tee metering"
```

---

### Task 9: Metrics endpoint behavior

**Files:**
- Test: `gateway/src/test/java/llm/gateway/MetricsTest.java`
- Modify: nothing if Task 8 left `render()` correct — this task locks the exposition format with tests.

**Interfaces:**
- Consumes: `Metrics` (Task 6/8).
- Produces: a stable Prometheus text format for `/metrics`: `gateway_requests_total{status="..."}`, `gateway_usage_events_total`, `gateway_streams_active`. Promtail/Prometheus scrape this in a later phase.

- [ ] **Step 1: Write the failing test**

`MetricsTest.java`:

```java
package llm.gateway;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricsTest {

    @Test
    void rendersPrometheusTextFormatWithCountersAndGauge() {
        Metrics metrics = new Metrics();
        metrics.request(200);
        metrics.request(200);
        metrics.request(413);
        metrics.usageEvent();
        metrics.streamsActive(true);

        String rendered = metrics.render();

        assertTrue(rendered.contains("# TYPE gateway_requests_total counter"));
        assertTrue(rendered.contains("gateway_requests_total{status=\"200\"} 2"));
        assertTrue(rendered.contains("gateway_requests_total{status=\"413\"} 1"));
        assertTrue(rendered.contains("gateway_usage_events_total 1"));
        assertTrue(rendered.contains("gateway_streams_active 1"));
    }
}
```

- [ ] **Step 2: Run test to verify it passes**

Run: `./gradlew :gateway:test --tests 'llm.gateway.MetricsTest'`
Expected: PASS — one line per counter, labeled keys rendered as-is.

- [ ] **Step 3: Run full module tests**

Run: `./gradlew :gateway:test`
Expected: PASS.

- [ ] **Step 4: Commit**

```bash
git add gateway/
git commit -m "test: pin prometheus exposition format"
```

---

### Task 10: Deploy — kind, kustomize, Makefile, smoke-lite

**Files:**
- Create: `Dockerfile`
- Create: `deploy/kind.yaml`, `deploy/base/kustomization.yaml`, `deploy/base/postgres.yaml`, `deploy/base/redis.yaml`, `deploy/overlays/kind/kustomization.yaml`, `deploy/overlays/kind/gateway.yaml`, `deploy/verify-cluster.sh`
- Create: `scripts/smoke-lite.sh`
- Create: `Makefile`

**Interfaces:**
- Consumes: `Main` env contract from Task 6: `GATEWAY_PORT`, `GATEWAY_STATIC_KEY`, `GLM_BASE_URL`, `GLM_API_KEY`.
- Produces: the `make` interface (`up down deploy smoke-lite test build db-forward`) every later phase builds on; gateway reachable at `http://127.0.0.1:30080/v1/messages`.

- [ ] **Step 1: Dockerfile**

```dockerfile
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY gateway/build/install/gateway/ ./
EXPOSE 8080
ENTRYPOINT ["bin/gateway"]
```

- [ ] **Step 2: kind + base manifests**

`deploy/kind.yaml`:

```yaml
kind: Cluster
apiVersion: kind.x-k8s.io/v1alpha4
name: llm
nodes:
  - role: control-plane
    extraPortMappings:
      - containerPort: 30080
        hostPort: 30080
        protocol: TCP
```

`deploy/base/postgres.yaml` (StatefulSet — matches genie's base pattern):

```yaml
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: postgres
  labels: { app: postgres }
spec:
  serviceName: postgres
  replicas: 1
  selector: { matchLabels: { app: postgres } }
  template:
    metadata: { labels: { app: postgres } }
    spec:
      containers:
        - name: postgres
          image: postgres:16
          ports: [ { containerPort: 5432 } ]
          env:
            - name: POSTGRES_PASSWORD
              valueFrom: { secretKeyRef: { name: llm-secrets, key: db-password } }
            - name: POSTGRES_DB
              value: llm
          readinessProbe:
            exec: { command: [ "pg_isready", "-U", "postgres" ] }
            initialDelaySeconds: 5
---
apiVersion: v1
kind: Service
metadata: { name: postgres }
spec:
  selector: { app: postgres }
  ports: [ { port: 5432, targetPort: 5432 } ]
```

`deploy/base/redis.yaml`:

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: redis
  labels: { app: redis }
spec:
  replicas: 1
  selector: { matchLabels: { app: redis } }
  template:
    metadata: { labels: { app: redis } }
    spec:
      containers:
        - name: redis
          image: redis:7
          ports: [ { containerPort: 6379 } ]
          readinessProbe:
            exec: { command: [ "redis-cli", "ping" ] }
            initialDelaySeconds: 3
---
apiVersion: v1
kind: Service
metadata: { name: redis }
spec:
  selector: { app: redis }
  ports: [ { port: 6379, targetPort: 6379 } ]
```

`deploy/base/kustomization.yaml`:

```yaml
resources:
  - postgres.yaml
  - redis.yaml
```

- [ ] **Step 3: overlay + verify script**

`deploy/overlays/kind/gateway.yaml`:

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: gateway
  labels: { app: gateway }
spec:
  replicas: 2
  selector: { matchLabels: { app: gateway } }
  template:
    metadata: { labels: { app: gateway } }
    spec:
      containers:
        - name: gateway
          image: llm/gateway
          ports: [ { containerPort: 8080 } ]
          env:
            - name: GATEWAY_PORT
              value: "8080"
            - name: GATEWAY_STATIC_KEY
              valueFrom: { secretKeyRef: { name: llm-secrets, key: gateway-static-key } }
            - name: GLM_BASE_URL
              value: "https://api.z.ai/api/anthropic"
            - name: GLM_API_KEY
              valueFrom: { secretKeyRef: { name: llm-secrets, key: glm-api-key } }
          readinessProbe:
            httpGet: { path: /healthz, port: 8080 }
            initialDelaySeconds: 3
---
apiVersion: v1
kind: Service
metadata: { name: gateway }
spec:
  type: NodePort
  selector: { app: gateway }
  ports:
    - port: 80
      targetPort: 8080
      nodePort: 30080
```

`deploy/overlays/kind/kustomization.yaml`:

```yaml
resources:
  - gateway.yaml
images:
  - name: llm/gateway
    newTag: "0000000"
```

`deploy/verify-cluster.sh`:

```bash
#!/usr/bin/env bash
# Fail-closed cluster verification after `make up` / `make deploy`.
set -euo pipefail
kubectl -n llm wait --for=condition=ready pod -l app=postgres --timeout=120s
kubectl -n llm wait --for=condition=ready pod -l app=redis --timeout=60s
echo "infra ready"
```

```bash
chmod +x deploy/verify-cluster.sh
```

- [ ] **Step 4: Makefile (genie pattern)**

`Makefile`:

```make
COMMIT := $(shell git rev-parse --short HEAD)
IMG := llm/gateway:$(COMMIT)

.PHONY: help up down deploy smoke-lite test build db-forward

help:
	@grep -E '^[a-z-]+:.*#' Makefile | sed 's/:.*#/#/'
up:     ## kind create + postgres/redis (infra base only; never touches a deployed service)
	kind create cluster --config deploy/kind.yaml || true
	kubectl create namespace llm || true
	kubectl -n llm create secret generic llm-secrets \
	  --from-literal=db-password="$${LLM_DB_PASSWORD:-llm-dev}" \
	  --from-literal=gateway-static-key="$${GATEWAY_STATIC_KEY:-$$(openssl rand -hex 24)}" \
	  --from-literal=glm-api-key="$${GLM_API_KEY:?GLM_API_KEY must be set}" || true
	kubectl apply -k deploy/base
	./deploy/verify-cluster.sh
	@echo "static key: $$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.gateway-static-key}' | base64 -d)"
down:   ## delete cluster
	kind delete cluster --name llm
deploy: ## installDist -> image -> kind load -> apply -k -> rollout -> smoke-lite
	./gradlew :gateway:installDist
	docker build -t $(IMG) .
	kind load docker-image $(IMG) --name llm
	rm -rf build/k8s && cp -R deploy build/k8s
	sed -i '' -E 's/newTag: .*/newTag: "$(COMMIT)"/' build/k8s/overlays/kind/kustomization.yaml
	kubectl apply -k build/k8s/overlays/kind
	kubectl -n llm rollout status deployment/gateway --timeout=120s
	$(MAKE) smoke-lite
smoke-lite:  ## end-to-end smoke through the kind NodePort (real token chain)
	./scripts/smoke-lite.sh
test:   ## all module tests
	./gradlew test
build:
	./gradlew build
db-forward:  ## port-forward pg+redis to localhost (ctrl-c stops)
	@echo "forwarding :5432 :6379"
	@trap 'kill $$(jobs -p) 2>/dev/null || true' INT TERM EXIT; \
	kubectl -n llm port-forward svc/postgres 5432:5432 & \
	kubectl -n llm port-forward svc/redis 6379:6379 & \
	wait
```

- [ ] **Step 5: smoke-lite script**

`scripts/smoke-lite.sh`:

```bash
#!/usr/bin/env bash
# End-to-end smoke through the kind NodePort: non-stream + stream against the
# deployed gateway. Fails closed on missing config.
set -euo pipefail

BASE="${LLM_PROXY_URL:-http://127.0.0.1:30080}"
KEY="${GATEWAY_STATIC_KEY:-$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.gateway-static-key}' | base64 -d)}"
MODEL="${GLM_MODEL:-glm-4.6}"

echo "== healthz"
curl -fsS "$BASE/healthz" && echo

echo "== non-streaming /v1/messages"
curl -fsS "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "{\"model\":\"$MODEL\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
  | tee /tmp/llm-smoke-nonstream.json
echo
python3 - <<'EOF'
import json
with open("/tmp/llm-smoke-nonstream.json") as f:
    body = json.load(f)
assert body.get("usage", {}).get("input_tokens", 0) > 0, f"no input_tokens in {body}"
print("non-stream OK: usage", body["usage"])
EOF

echo "== streaming /v1/messages"
curl -fsSN "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "{\"model\":\"$MODEL\",\"max_tokens\":16,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
  | tee /tmp/llm-smoke-stream.txt
echo
grep -q "event: message_start" /tmp/llm-smoke-stream.txt
grep -q "event: message_stop" /tmp/llm-smoke-stream.txt
echo "stream OK"

echo "== /metrics"
curl -fsS "$BASE/metrics" | grep -E "^gateway_requests_total\{status=\"200\"\}" || {
  echo "metrics missing request counters"; exit 1; }
echo "smoke-lite green"
```

```bash
chmod +x scripts/smoke-lite.sh
```

- [ ] **Step 6: Verify the full loop**

Run: `make up && make deploy`
Expected: cluster created, infra ready, image built and rolled out (2/2 ready), smoke-lite green through `127.0.0.1:30080` (requires `GLM_API_KEY` in the environment of `make up`; if the key is absent, `up` fails fast by design — D11 fail-closed).

- [ ] **Step 7: Commit**

```bash
git add Dockerfile deploy/ scripts/ Makefile
git commit -m "ci: kind deploy pipeline with smoke-lite"
```

---

### Task 11: Milestone verification + GLM usage-dialect spike

**Files:**
- Create: `scripts/probe-usage.sh`
- Create: `docs/notes/glm-usage-dialect.md` (spike findings — content comes from running the probe)
- Modify: `docs/specs/2026-10-27-llm-proxy-design.md` only if findings contradict an assumption (amend the decision log in the same commit — repo rule 1).

**Interfaces:**
- Consumes: deployed gateway from Task 10; GLM key from env.
- Produces: the milestone (spec build-order step 1): **Claude Code works through the gateway**. The spike note is the input to phase 6's dialect map and the cache-hit e2e test.

- [ ] **Step 1: Write the probe script**

`scripts/probe-usage.sh`:

```bash
#!/usr/bin/env bash
# Dialect spike: what usage fields does GLM's Anthropic-compatible endpoint
# actually return, with and without cache_control? Two turns, same prefix.
set -euo pipefail

KEY="${GLM_API_KEY:?GLM_API_KEY must be set}"
BASE="${GLM_BASE_URL:-https://api.z.ai/api/anthropic}"
MODEL="${GLM_MODEL:-glm-4.6}"

BODY=$(cat <<EOF
{
  "model": "$MODEL",
  "max_tokens": 32,
  "system": [{"type": "text", "text": "You are a terse assistant.", "cache_control": {"type": "ephemeral"}}],
  "messages": [{"role": "user", "content": "Reply with exactly: OK"}]
}
EOF
)

echo "== turn 1 (cold)"
curl -fsS "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "$BODY" | python3 -m json.tool

echo "== turn 2 (same prefix — cache should hit if supported)"
curl -fsS "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "$BODY" | python3 -m json.tool
```

```bash
chmod +x scripts/probe-usage.sh
```

- [ ] **Step 2: Run the probe and record findings**

Run: `GLM_API_KEY=... ./scripts/probe-usage.sh | tee /tmp/glm-probe.out`

Create `docs/notes/glm-usage-dialect.md` from the actual output, using this template (fill every line from observation, never assumption):

```markdown
# GLM Anthropic endpoint — usage dialect (spike 2026-10-28)

Run: `scripts/probe-usage.sh` against `$GLM_BASE_URL` default.

## Fields observed in `usage` (non-streaming)
- input_tokens:            <observed — present/absent, value shape>
- output_tokens:           <observed>
- cache_creation_input_tokens: <observed — Anthropic name or absent>
- cache_read_input_tokens: <observed — Anthropic name or absent>
- any non-Anthropic fields:   <e.g. prompt_cache_hit_tokens — names + meaning>

## Streaming (`message_start` / `message_delta`) usage fields
- message_start.usage: <observed fields>
- message_delta.usage: <observed fields>

## Turn 2 cache behavior
- Did any cache field change between turns? <yes/no + which>
- Conclusion for the cache-hit e2e test: <which field proves a cache read>

## Consequence for the metering dialect map (spec phase 6)
- GLM mapping: <provider field -> UsageEvent field>
```

- [ ] **Step 3: Milestone — Claude Code through the gateway**

In a fresh terminal (not this session's Claude Code):

```bash
export ANTHROPIC_BASE_URL=http://127.0.0.1:30080
export ANTHROPIC_AUTH_TOKEN="$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.gateway-static-key}' | base64 -d)"
export ANTHROPIC_MODEL=glm-4.6
claude
```

Verify inside that session: a simple prompt answers; a file read + edit works (tool loop through the proxy). Then verify metering:

```bash
kubectl -n llm logs deployment/gateway | grep '"keyId"' | tail -5
```

Expected: JSON usage lines with non-zero token counts and `ttftMs`/`latencyMs` populated.

- [ ] **Step 4: Full gate before claiming done**

Run: `./gradlew check && make deploy`
Expected: coverage verification passes (≥80% excluding wiring); redeploy + smoke-lite green.

- [ ] **Step 5: Commit**

```bash
git add scripts/probe-usage.sh docs/notes/glm-usage-dialect.md
git commit -m "docs: glm usage dialect spike findings"
```

---

## Self-review notes

- **Spec coverage (phase 0–1 scope):** scaffold + AGENTS.md (Task 1); UsageEvent contract (Task 2); auth + error shapes (Task 3); tee + facts (Task 4); fake provider (Task 5); byte-faithful pass-through + golden bytes + header faithfulness + error passthrough + fail-closed key (Task 6); usage parsers (Task 7); streaming + metering + metrics (Tasks 8–9); kind deploy + Makefile + smoke-lite (Task 10); milestone + spike (Task 11). Postgres/Redis deploy unused-until-phase-2 by design (spec D12 infra base). Rate limits, budgets, affinity, failover, second provider, Redis Streams consumer: explicitly out of scope — phase 3–6 plans.
- **Type consistency:** `ProviderResult(status, headers, body)`, `UsageSnapshot(inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens)`, `RequestFacts(model, userId, stream)`, `TeeResult(body, truncated)`, and the `MessagesHandler` constructor chain are used with identical shapes in Tasks 6–9.
