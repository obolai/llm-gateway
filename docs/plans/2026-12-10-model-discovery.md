# Plan: `GET /v1/models`

```yaml
spec: 2026-12-10-model-discovery@0.1
criticality: T1            # de-escalated from T2 by Jay, recorded in the spec
implementer-tier: capable
seats:
  implementer: (current session model)
  reviewer: one seat over the whole diff
```

Context: one new read-only endpoint. It reuses the existing key lookup and the
registry already in memory; it touches neither Redis nor the forward path. The
only thing that can go wrong silently is the authorization filter, so that is
where the pins concentrate.

## Task 1 — the handler

**New:** `gateway/src/main/java/llm/gateway/ModelsHandler.java`

```java
final class ModelsHandler implements HttpHandler {
    ModelsHandler(KeyPolicySource authSource, ModelRegistry registry, Log log) { ... }
}
```

Behaviour, in order:

1. `GET` only; anything else answers **405** with `AnthropicErrors.methodNotAllowed()`
   (a new factory returning `{"type":"error","error":{"type":"invalid_request_error",
   "message":"method not allowed"}}`).
2. Authenticate with the same bearer lookup `RequestAdmission` uses: a missing or
   unknown token answers **401** with `AnthropicErrors.unauthorized()`, byte-identical
   to the messages path. A `PolicyLookupException` answers the same 401 and logs
   `policy_lookup_failed` — the key is not at fault, and the client learns nothing.
3. Build the listing: every registry id whose **authorized model** is permitted —
   `allowlist.contains("*")` or `allowlist.contains(authorizedModel(id))`, where
   `authorizedModel(id)` is the target entry's id when the entry's `modelId` names
   another registry entry, else the id itself. Sorted by id.
4. Serialise:

```json
{"data":[{"id":"glm-5.3","type":"model","display_name":"glm-5.3",
          "created_at":"2026-12-10T00:00:00Z"}],
 "first_id":"glm-5.3","last_id":"minimax-m3.1-flash","has_more":false}
```

`created_at` is the registry version's date at midnight UTC — identical on every
row. An empty listing answers `data: []`, `first_id: null`, `last_id: null`,
`has_more: false`.

5. One `request` line through the shared logger, as every other northbound request
   emits. **No usage event, no enforcement call, no Redis.**

**Modify:** `gateway/src/main/java/llm/gateway/HttpGatewayServer.java` — register
`/v1/models`; the constructor gains the handler.

**Extract, do not duplicate:** the alias-authorization rule currently inline at
`RequestAdmission.java:128-135` moves into one helper both call sites share, so
the list and the routing check cannot drift apart.

## Task 2 — pins

`ModelsHandlerTest` (in-JVM, static-key source, a fixture registry):

- exact JSON: key order, `first_id`/`last_id`, `has_more`, `created_at` value.
- a `*` key sees every registry id; a key allowed `glm-5.4` sees `glm-5.4` **and**
  `claude-opus-4-7`; a key allowed only `claude-opus-4-7` sees **neither** and is
  refused that alias on the messages path — the same table asserted against both
  endpoints, which is the point of the shared helper.
- 401 body byte-identical to the messages-path 401.
- 405 for `POST`, `PUT`, `DELETE`.
- zero Redis calls and zero usage events on a 200 (fake enforcement + fake sink).
- a key with an exhausted budget still gets 200.

## Acceptance

- `./gradlew build` green, coverage gate green, no raw prints.
- No change to any existing northbound behaviour: the full existing suite green,
  golden-bytes untouched.

## Execution log

- [2026-12-10] Plan written; spec de-escalated to T1 at the owner's direction.
- [2026-12-10] Implemented in one pass. `ModelsHandler`, `ModelAllowlist` (the
  alias-authorization rule, now shared with `RequestAdmission`), the
  `methodNotAllowed` factory, and `RequestLine.elapsedMs` (one home for the
  line's clock, replacing `MessagesHandler`'s private copy). Seven pins, 345
  tests green, coverage gate green.
- [2026-12-10] **Ripple I should have enumerated first:** `HttpGatewayServer`'s
  constructor gained a parameter, which broke ten test call sites across nine
  files. The rule says grep for callers before changing a signature; I found
  them by compile error instead. Cost: one compile-fail cycle, no rework.
- [2026-12-10] Three intermittent failures appeared during the first full runs —
  each a wrong status from an HTTP test, each passing alone. Ran six suites on
  this branch and six on an unmodified `main` worktree: 0/6 failures on both.
  Consistent with the recorded pre-existing suite flake, not with this change.
