# Phase 4 Plan: Redis Enforcement (Rate Limits + Budgets)

```yaml
spec: 2026-12-08-llm-proxy-phase-4@0.4
criticality: T2            # inherited
implementer-tier: capable  # full repository access, reads specs/plans; decision-completeness assumed
# Frozen at dispatch. From that moment the execution log outranks this plan:
# every mid-flight deviation lands as a logged ruling (what changed, why,
# cost-if-wrong) — never as an edit here.
```

Context: the spec's eight decisions become five tasks. The enforcement seat is
new code in two packages (`llm.gateway.redis`, `llm.gateway.enforce`), one
contract change (`KeyPolicy`), one registry data restamp (CNY→USD), and one
deployment wiring. **Single currency throughout** (spec 0.4): the price book is
USD at international list prices, counters are micro-USD, no FX, no migration.
The request body path is untouched — enforcement runs after the allowlist check
inside `RequestAdmission`, where the model and its registry entry are already
resolved; D7's byte-fidelity surface is not on any of these paths.

## Constants — the single home for exact values

| Name | Value | Where |
|---|---|---|
| `REDIS_HOST` / `REDIS_PORT` | `redis` / `6379` | env, `GatewayConfig` (existing `env()` idiom) |
| `REDIS_POOL_SIZE` / `REDIS_READ_TIMEOUT_MS` | `8` / `2000` | env, same |
| `BUDGET_ESTIMATE_MICROS` | `200000` (= $0.20) | env → `EnforcementConfig` |
| `rl:{keyId}` | ZSET, member = request id, score = epoch ms, TTL 70,000 ms | P4-2/P4-8 |
| `budget:{keyId}:{yyyyMMdd}` | counter, micro-USD, TTL 144,000,000 ms (40 h) | P4-3/P4-8 |
| `budget:team:{teamId}:{yyyyMM}` | counter, micro-USD, TTL 3,456,000,000 ms (40 d) | P4-3/P4-8 |
| Rate window | 60,000 ms, UTC `Clock` injected | P4-8 |
| Day/month key stamp | UTC, `DateTimeFormatter.ofPattern("yyyyMMdd")` / `("yyyyMM")` | P4-8 |
| `centsToMicros` | `cents * 10_000L` | P4-3 |
| `costMicros(tokens, pricePerMillion)` | `Math.round(tokens * pricePerMillion)` — USD, never converted (e.g. 1,000,000 tokens × $1.40/M → 1,400,000 micros) | P4-4 |
| Metrics | `gateway_enforcement_degraded_total`, `gateway_budget_soft_alerts_total`, `gateway_budget_adjust_failures_total` | P4-5/P4-6 |

**Registry restamp (T5 executes this verbatim; official z.ai international list,
USD per 1M tokens; `currency: USD` on every row):**

| registry model | input | output | cache_write | cache_read | note |
|---|---|---|---|---|---|
| glm-5.4 / glm-5.3 / glm-5.2 | 1.40 | 4.40 | 1.40 | 0.26 | no separate write fee, storage limited-time free → write priced as input |
| glm-5.3-flash | 0.15 | 0.50 | 0.15 | 0.03 | |
| glm-4.7 | 0.60 | 2.20 | 0.60 | 0.11 | added 2026-12-09, live-verified HTTP 200 |
| glm-4.6 | 0.60 | 2.20 | 0.60 | 0.11 | |
| claude-opus-4-7 | 1.40 | 4.40 | 1.40 | 0.26 | mirrors glm-5.4 (aligned 2026-12-09) |
| claude-sonnet-4-6 | 1.40 | 4.40 | 1.40 | 0.26 | mirrors glm-5.3 (aligned 2026-12-09) |
| deepseek-* rows | unchanged | unchanged | unchanged | unchanged | already USD |

Registry version `2026-12-09.1` — the restamp landed pre-dispatch (2026-12-09).

Client-facing strings (client-visible decisions, pinned verbatim):

| Case | Status | Body (`AnthropicErrors.`) | Extra header |
|---|---|---|---|
| rpm breach | 429 | `rateLimited("rpm limit reached for this key, retry after {n}s")` | `Retry-After: {n}` (n = ceil(ms/1000)) |
| key budget exhausted | 429 | `rateLimited("daily cap ${x} reached, resets 00:00 UTC")`, x = `cents/100` formatted `#,##0.00` | — |
| team budget exhausted | 429 | `rateLimited("team monthly cap ${x} reached")` | — |
| enforcement down, budget-bound | 503 | `overloaded("rate limit and budget enforcement are unavailable, retry shortly")` | — |

## Task 1 — RESP2 client (`gateway`, package `llm.gateway.redis`)

**Interfaces (exact):**

```java
public interface RedisClient {
    /** Runs one Lua script; the reply must be an integer (`:`), else protocol error. */
    long evalLong(String script, List<String> keys, List<String> args);
    /** Liveness probe; `+PONG` expected. */
    void ping();
}

public final class Resp2Client implements RedisClient {
    public Resp2Client(String host, int port, int poolSize, Duration readTimeout) { ... }
}
public final class RedisUnavailableException extends RuntimeException { ... }
```

Mechanics (pattern-pointer: blocking I/O style of `AnthropicProviderClient`,
delta = RESP2 not HTTP): fixed socket array guarded by a `Semaphore(poolSize)`;
borrow → encode → read reply → return; on any `IOException` or protocol
mismatch, close, evict, throw `RedisUnavailableException`; the pool lazily
re-fills to size on later borrows. Encoding: `*<n>\r\n` then per argument
`$<len>\r\n<utf8>\r\n`. Reply parsing by first byte: `+` (status, read to
CRLF, `PING` checks `PONG`), `-` → `RedisUnavailableException` carrying the
message, `:` → long, `$`/`*` → `RedisUnavailableException` (integer-only by
this client's contract). Virtual-thread compatible (plain blocking reads).

**Pins:**
- `Resp2ClientTest` against an in-JVM `ServerSocket` fake:
  - *Wire bytes:* `ping()` sends exactly `*1\r\n$4\r\nPING\r\n`; an `evalLong`
    call with 1 key + 3 args sends the exact 5-element array bytes (assert on
    byte arrays).
  - *Replies:* `+PONG\r\n` → silent success; `:42\r\n` → 42; `-ERR bad\r\n` →
    `RedisUnavailableException` with `ERR bad`; `$3\r\nfoo\r\n` → protocol
    error; truncated stream / slow server beyond `readTimeout` →
    `RedisUnavailableException`.
  - *Pool:* `poolSize` concurrent borrows serialize; a released slot serves
    the next borrower; an evicted socket is replaced on the next borrow.

## Task 2 — enforcement core (`gateway`, package `llm.gateway.enforce`)

**Interfaces (exact):**

```java
public sealed interface EnforcementResult permits Allowed, RateLimited,
        BudgetExceeded, EnforcementUnavailable {}
public record Allowed(long keyTotalMicros, long keyLimitMicros,
                      long teamTotalMicros, long teamLimitMicros) implements EnforcementResult {}
public record RateLimited(long retryAfterMs) implements EnforcementResult {}
/** which = "daily" | "team-monthly"; limitMicros for the hint's dollar figure. */
public record BudgetExceeded(String which, long limitMicros) implements EnforcementResult {}
public record EnforcementUnavailable(String cause) implements EnforcementResult {}

public final class Enforcement {
    public Enforcement(RedisClient redis, Clock clock, EnforcementConfig cfg, Metrics metrics) { ... }
    /** P4-1: unlimited policy → zero Redis calls. */
    public EnforcementResult check(KeyPolicy policy, String requestId) { ... }
    /** Post-response correction: delta = actual − estimate, applied to both counters. */
    public void adjust(KeyPolicy policy, long actualMicros) { ... }
}
public record EnforcementConfig(long estimateMicros) {}
```

`check` order: rpm (skip if 0) → key daily (skip if 0) → team monthly (skip if
0). A `RedisUnavailableException` from the rpm call → log-and-metric
(`gateway_enforcement_degraded_total`), continue to budget; from a budget call
→ `EnforcementUnavailable` (fail closed, P4-6). Soft alert: on `Allowed`, if
`keyLimit > 0 && keyTotal * 10 >= keyLimit * 8` (same for team) → one
`budget_soft_alert` warn log line (key/team/utilization) +
`gateway_budget_soft_alerts_total`. `adjust` failures: warn log
`budget_adjust_failed` + `gateway_budget_adjust_failures_total`, never throw.

**The three Lua scripts (the code is the decision — atomicity semantics):**

```lua
-- RATE.lua   KEYS[1]=rl:{keyId}  ARGV: now_ms, window_ms(60000), rpm, request_id
-- returns retry_after_ms on deny, 0 on allow
redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, tonumber(ARGV[1]) - tonumber(ARGV[2]))
if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[3]) then
  local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
  local retry = tonumber(ARGV[2])
  if oldest[2] then retry = math.max(1, tonumber(oldest[2]) + tonumber(ARGV[2]) - tonumber(ARGV[1])) end
  return retry
end
redis.call('ZADD', KEYS[1], tonumber(ARGV[1]), ARGV[4])
redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[2]) + 10000)
return 0
```

```lua
-- BUDGET_CHECK.lua   KEYS[1]=counter  ARGV: estimate_micros, limit_micros(<=0 = unlimited), ttl_ms
-- returns -1 on deny, else the new total (>= 0); a denied request consumes nothing
local current = tonumber(redis.call('GET', KEYS[1]) or '0')
local nxt = current + tonumber(ARGV[1])
if tonumber(ARGV[2]) > 0 and nxt > tonumber(ARGV[2]) then return -1 end
redis.call('INCRBY', KEYS[1], tonumber(ARGV[1]))
redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[3]))
return nxt
```

```lua
-- BUDGET_ADJUST.lua   KEYS[1],KEYS[2]=key+team counters  ARGV: delta_micros, day_ttl_ms, month_ttl_ms
for i = 1, 2 do
  redis.call('INCRBY', KEYS[i], tonumber(ARGV[1]))
  redis.call('PEXPIRE', KEYS[i], tonumber(ARGV[i + 1]))
end
return 1
```

**Pins:** with a recording fake `RedisClient` (captures script/keys/args,
returns scripted values; UTC-fixed `Clock`):
- Unlimited policy → zero invocations; limited → exact keys/args per the
  constants table (day/month stamp from the clock).
- rpm deny → `RateLimited(ms)`; allow → 0 passthrough.
- Budget deny (`-1`) → `BudgetExceeded(which, limitMicros)`; allow → totals
  surface for the 80% boundary test (79.99% no alert, 80% alert, both tiers).
- Fake throwing on the rpm call + budget-bearing policy → allowed + degraded
  counter; throwing on a budget call → `EnforcementUnavailable`; rpm-only
  policy + throwing → allowed + counter (P4-6 split, all three legs).
- `adjust`: delta = actual − estimate incl. negative; both counters get the
  call with correct TTLs; throwing fake → no propagation.
- `Money` pins: `centsToMicros` boundaries (0, 1, negative-limit);
  `costMicros` (1,000,000 × 1.40 → 1,400,000; fractional rounding pinned).

## Task 3 — contract ripple + admission wiring

**Contract change:** `KeyPolicy` gains one component, `long monthlyBudgetCents`
(team's USD monthly from the join), appended after `rpmLimit`. **Ripple
(pre-flight grep done):** all positional constructors sweep in this task —
`StaticKeyPolicySource` (ALLOW_ALL → `0`), `PostgresKeyPolicySource` (SQL adds
`t.monthly_budget_cents`; maps it), and the 12 test constructors found by the
grep (`MessagesHandlerMeteringTest`, `GatewayAuthTest` ×2,
`GatewayStreamingTest`, `RequestLogOutcomesTest` ×2, `RequestLogTraceTest` ×2,
`FakeKeyPolicySourceTest` ×2, `GatewayRoutingTest`, plus any the compiler
finds). No migration, no admin-API or CLI change — the V1 columns are the full
budget surface (spec 0.4). Every task ends green — the sweep completes inside
Task 3.

**Wiring:** `MessagesHandler` constructs `Enforcement` (from `GatewayConfig`'s
new `RedisClient` + `EnforcementConfig`) and passes it to `RequestAdmission`
(constructor +1 param; sweep its test call sites the same way). In
`RequestAdmission`, after the allowlist pass:
`enforcement.check(policy, requestId)` → map `RateLimited`/`BudgetExceeded` to
`Refused` 429 (+ `Retry-After` via the existing `RequestOutcome.rejected`
overload that carries a trailing parameter — mirror it with a headers
variant), `EnforcementUnavailable` → `Refused` 503. New `AnthropicErrors`
factories `rateLimited(String)` → `rate_limit_error` and `overloaded(String)`
→ `overloaded_error`, strings per the constants table. Refused requests are
never metered — the standing `Admission` contract; add the 429/503 legs to
whichever test pins that invariant today.

**Pins:**
- 429 rpm: status, exact body bytes (golden, per constants table), `Retry-After`
  = ceil(ms/1000); 429 budget (daily + team variants): exact hint strings.
- 503 enforcement-down: exact body, only for budget-bearing policies.
- Enforcement runs inside admission, after the allowlist pass: an over-limit
  request never reaches the forward path (fake upstream receives nothing;
  assert via the existing stub-exchange support).
- Unlimited key + throwing fake `RedisClient`: request proceeds (P4-1 e2e).

## Task 4 — post-response budget adjustment

In `MessagesHandler.forward`'s completion path, beside the existing `meter(...)`
call: if the policy is budget-bearing and the response has a `UsageSnapshot`,
compute `actualMicros = Σ costMicros(tokens_i, price_i)` over the four token
counts, prices from the registry's `PriceEntry` of the **served** logical
model (codec guarantees a row exists; served model per
`admitted.attempts().getLast()`), then `enforcement.adjust(policy, actualMicros)`
on the meter-emit async path (pattern-pointer: the existing usage-event
emission executor; delta = fire-and-forget with the failure logging from
Task 2). Zero-token completions (client gone) → `actualMicros = 0`, delta =
`−estimate` — the reservation is released.

**Pins:** adjustment arithmetic unit (negative delta both tiers); price lookup
per served model; missing-price row → startup already fail-closed, runtime
assert skips adjust with `budget_adjust_failed` log; async failure leaves the
response untouched (throwing fake, response assertions unchanged).

## Task 5 — registry restamp + deploy + smoke

- **Registry rollout**: the restamp landed pre-dispatch (2026-12-09, registry
  `2026-12-09.1` — USD international prices, glm-4.7 added live-verified,
  glm-5v-turbo removed, aliases aligned to the owner's dispatch env;
  `ModelRegistryTest` swept; full suite green on the change). T5 rolls the
  file to the cluster: `make policy` + gateway restart, then the smoke legs
  double as re-verification that every kept model resolves through the
  deployed gateway.
- `deploy/overlays/kind`: gateway env gains `REDIS_HOST=redis`,
  `REDIS_PORT=6379` (defaults already point there; explicit for the audit
  trail). No new infra — `deploy/base/redis.yaml` serves since phase 0.
- `make smoke-lite` extension (real state, never bare status codes):
  1. rpm: create a test key with `rpm_limit` = small (e.g. 3); burst 2× limit
     through NodePort → later calls get 429 with `Retry-After` present; spaced
     requests pass.
  2. budget: key with `daily_budget` = $0.01 (cents 1 < estimate) → first
     request 429 with the daily-cap hint; assert via `kubectl exec redis --
     redis-cli GET budget:{keyId}:{day}` that nothing was consumed on deny.
  3. TTLs: `redis-cli TTL` on `rl:*` and `budget:*` keys > 0.
  4. Existing flows (unlimited personal key, stream + non-stream, failover)
     unchanged — the regression leg.

## Sequencing constraints

T1 → T2 → T3 → T4 → T5 strict order. Conflict-scan rows:
- `RedisClient` (T1) is consumed by T2's `Enforcement` and T3's wiring —
  interface freezes in T1; later changes are additive methods only.
- `KeyPolicy` constructor changes in T3; T4/T5 tests construct policies —
  they compile after T3's sweep.
- `Metrics` gains methods in T2 (used by T3/T4); additive only.
- The registry restamp (T5) must precede the live deploy; unit tests in T4 use
  injected price values, so T4 may land before the restamp.

## Acceptance criteria

- Every task boundary: `./gradlew build` green (rule 4).
- Suite: all existing tests + new pins green; module coverage ≥ 80%
  (design §Testing).
- Golden: 429/503 bodies pinned byte-exact; golden-bytes body-fidelity tests
  untouched and green (enforcement never rewrites the body).
- `make smoke-lite` green including the three new legs; deploy to kind with
  the USD registry; `make check-sdd` clean.

## Execution log (working state)

- [2026-12-09] Dispatched. Branch `phase-4-redis-enforcement` from
  `main@28c91b6`. Seats: controller = the planning session; implementer and
  per-task reviewer subagents at model `sonnet` (glm-5.3 via the dispatch
  env); final whole-branch review at `opus` (glm-5.4). Standing known-unknown:
  one model family across author and every seat (§10 reviewer independence) —
  recorded, not mitigated.
- [2026-12-09] T1 implementer complete (27 tool calls, ~13 min). Output:
  `llm.gateway.redis` — RedisClient, Resp2Client, RedisUnavailableException,
  Resp2ClientTest; no other path touched; no conflicts reported. Controller
  verification: full `./gradlew test` green on the branch. Review dispatched.
- [2026-12-09] T1 review: **PASS**, all 7 pins green, suite stable ×3.
  Dispositions — F1 (one test's intent comment runs 4 lines vs the 1–3 rule):
  **fix dispatched** to the implementer. F2 (plan erratum): the Task-1 pin
  says "5-element array"; correct RESP2 EVAL framing for 1 key + 3 args is 7
  elements (EVAL script numkeys key arg×3). Code and test assert the correct
  7-element framing; the plan's "5" is a miscount. **Ruling: code stands,
  pin's intent (byte-exact assertion) holds; cost-if-wrong: none.** F3 (`-`
  replies don't evict — fully framed, connection stays usable): **declined —
  consistent with the brief**, the evict clause covers IO/protocol mismatch
  only; documented in-code. F4 (per-read timeout, not total deadline):
  **declined — threat model is our own in-cluster Redis**, not an adversarial
  dribbler; total-deadline arithmetic exceeds the pinned mechanics;
  cost-if-wrong: a pathological Redis could hold one pool permit, bounded by
  health-probe restarts. F5 (over-eviction on unparseable `:` line):
  **declined — errs fail-closed, lazy refill makes it free.**
- [2026-12-09] T1 fix round F1 complete (comment-only, verified). Controller
  final check: redis test class exit 0. Implementer's full report confirmed
  the 7-element framing independently — both seats converged on the plan
  erratum. **T1 complete.**
- [2026-12-09] **Ruling 1** (pre-T2 dispatch): Task 2 pins
  `check(KeyPolicy, String)`, which consumes the team-monthly budget — but
  the `monthlyBudgetCents` component is scheduled in Task 3, so Task 2
  cannot compile as sequenced (the cross-task compile sequencing registry
  row, caught at dispatch). **Ruling: the KeyPolicy ripple — the component,
  `StaticKeyPolicySource`/`PostgresKeyPolicySource`, and the enumerated 12
  test constructors — moves into Task 2; Task 3 shrinks to admission wiring
  plus the error/metric surfaces.** Cost-if-wrong: none — identical diff,
  different task boundary.
- [2026-12-09] T2 implementer complete (83 tool calls, ~17 min). New
  `llm.gateway.enforce` (8 classes) + FakeRedisClient; ripple swept incl.
  compiler-found KeyPolicyTest ×3; `./gradlew clean test check` 281 tests
  green, coverage gate green, enforce package 100% line coverage. Two
  judgment calls flagged for review: KeyPolicyTest carries a real value
  (contract-enumeration test); Enforcement's four warn events use
  `Log.toStderr` because the pinned constructor carries no logger —
  **review focus: does request-path code comply with the logging rules?**
  Controller verification: `./gradlew test check` green on the branch.
- [2026-12-09] T2 review: **PASS**, 10/10 pins, Lua verbatim character-level,
  RedisClient frozen, ripple complete (18 constructor sites). **Ruling 2:**
  the plan's pinned 4-param constructor forced a self-constructed
  `Log.toStderr("gateway", WARN)`, breaching frozen logging-spec decisions
  L3 (threshold from `LOG_LEVEL`, read once at startup — a hard-coded WARN
  is unsilenceable and `budget_soft_alert` fires per-request at ≥80%) and
  L8 (requestId on any line about a request; `check` already receives it).
  A plan pin cannot override a shipped spec decision. **Ruling: the
  constructor gains `Log` as a 5th parameter; T3 wiring injects the service
  logger; the three check-path events carry requestId** (`budget_adjust_failed`
  stays keyId-scoped — adjust's pinned signature has no requestId). Declined:
  relocation to the T3 call site — `enforcement_degraded` is not derivable
  from the result types and the 80% logic would duplicate. Cost-if-wrong:
  none (additive param, single construction site). Dispositions: F1 (three
  intent comments >3 lines) — fix; F2 — ruling 2, both parts dispatched;
  N1 (daily estimate stands after a team deny or budget-path throw —
  conservative direction, inherent to per-dimension scripts) — recorded;
  N2 (team counter written even when team unlimited — matches the pin)
  — recorded; N3 (truncated utilization %) — fine; N4 (grandfathered
  identifier in a swept line) — noted for a later hygiene sweep.
- [2026-12-09] T2 fix round complete: F1 tightened (3 intents to ≤3 lines);
  ruling 2 implemented — constructor `(redis, clock, cfg, metrics, log)`,
  injected logger on all four events, requestId on the three check-path
  lines, adjust untouched; tests use `LogCapture.silent()` per repo idiom.
  281 tests / coverage gates green. Controller verification green. **T2
  complete.**
- [2026-12-09] T3 implementer complete (106 tool calls, ~19 min): admission
  wiring, GatewayConfig EnforcementSettings (env defaults + fail-fast),
  RequestOutcome headers variant, AnthropicErrors factories, 9 new tests
  (golden 429/503, Retry-After ceil, unlimited+throwing, allowlist-first,
  refused-never-metered legs); 290 tests green, gates green. **Ruling 3:**
  the plan pinned construction of Resp2Client/Enforcement inside
  MessagesHandler, which is mutually exclusive with test injection —
  construction sits in `Main` (authSource/providers idiom); Enforcement is
  the injected +1 param through MessagesHandler → RequestAdmission.
  Cost-if-wrong: none — same object graph, every pin runs as written.
  Controller verification green. Review dispatched.
- [2026-12-09] T3 review: **FAIL→fixed** — one blocker (test-only): the
  served-path tests asserted the metered event immediately after `send()`,
  racing the handler's post-response metering (the routing suite's
  `awaitEvent()` idiom exists for exactly this); fixed by replicating it,
  race gone over 3 forced runs. F2 (two 4-line intents) tightened. All 10
  pins otherwise PASS; product code had no defect. Side observation during
  the incident window: an unrelated production 422 (mcp_tool_use content
  block rejected by both providers after failover — body-rejection is not
  provider-unavailability) logged for the retro candidate list. **T3
  complete** after controller verification green.
- [2026-12-09] T4 implementer complete (64 tool calls, ~14 min): 7 new
  tests (exact adjust args incl. negative delta, failover priced under the
  failover row, zero-usage releases the estimate, adjust-time Redis failure
  leaves the response untouched, missing-price guard via a codec-bypass
  seam, unlimited never adjusts); 297 tests green. Plan erratum noted: the
  "usage-event emission executor" the plan pointed at does not exist — the
  usage sink runs inline in `forward()`'s finally on the request's virtual
  thread; the adjust sits there, after `meter(...)`. Cost-if-wrong:
  negligible. Judgment calls for review: pricing key = `served.modelId()`;
  the missing-price guard also increments the failures counter. Controller
  verification green. Review dispatched.
- [2026-12-09] T4 review: **PASS** — 9/9 pins, reviewer recomputed the test
  arithmetic independently (mapping-swap would give 324, not 234/117 — the
  fixtures discriminate); pricing-key reasoning verified (failover row,
  alias equivalence, guard covers the codec's per-id-not-per-model_id
  nuance); inline-in-finally placement confirmed past the client-visible
  window. Dispositions: F1 (guard comment 4 lines) — fix, reflow to 3 and
  tighten the codec-guarantee wording (F2 folded in); O1 (midnight-straddling
  release lands in the new day's counter — inherent to the pinned Lua,
  bounded by one estimate) recorded; O2 (adjust catches only
  RedisUnavailableException — test-fake hygiene) recorded; O3 (zero-usage +
  missing price skips the release — conservative) recorded; O4
  (Enforcement's own adjust-failed line lacks requestId — additive future
  change, correctly not attempted in-task) noted as follow-up candidate.
  **Third consecutive task with a >3-line comment finding — retro
  candidate: the rule's letter keeps costing a fix round; either tighten
  briefs or harvest a template.**
- [2026-12-09] T4 fix round complete: guard comment reflowed to 3 lines
  with the per-id vs per-model_id distinction stated plainly; test class
  green. Controller verification green. **T4 complete.**
- [2026-12-09] T5a (files only, no deploy) implementer complete: overlay env
  pair + three smoke legs with real-state assertions (burst/recovery,
  deny-consumes-nothing via redis-cli, TTLs); `bash -n` clean, kustomize
  render verified client-side. Review: **FAIL** — F1 (blocker): the burst's
  exact 3/3 tally false-reds on one transport flake (curl writes `000`,
  `wait` doesn't propagate; the leg has the highest flake surface and runs
  exactly in the post-rollout window — the chronic-false-red mode the
  registry row names). **Adjudication: bounded per-curl retry ONLY when no
  HTTP status was received (≤3 attempts, distinct failure message); never
  retry a received status — that would consume another admission and break
  the determinism the tally exists to prove.** F2: the budget leg's single
  curl gets the same wrapper. F3: pin the full body text with the
  retry-after tail. N3 one-word fix folded in; N1 `--max-time 15` folded
  into the wrapper. Fix dispatched.
- [2026-12-09] T5a fix complete: `gateway_request` wrapper implements the
  pinned semantics (retry only on no-status, ≤3 attempts, TRANSPORT verdict
  distinct from wrong-status); budget leg wrapped; full-body deny pin;
  recovery-loop 429 reporting. Implementer functionally tested the shipped
  wrapper text (closed port → 3 attempts → TRANSPORT; dummy 429 server →
  exactly one request served — finality proven). Controller spot-check of
  the wrapper + `bash -n` clean. **T5a complete** (files only). **T5b —
  deploy + live smoke — awaiting the owner's window.**
- [2026-12-09] **T5b deploy** (owner window opened): `make deploy` rolled
  gateway + control-plane to the branch image; registry `2026-12-09.1`
  (USD, 10 models) loaded and logged by both replicas. Smoke red twice.
  **Ruling 4** (harness sequencing, not product): the forced-failover leg's
  restore rollout was still killing pods when the rpm burst fired — last kill
  14:22:19, first burst request 14:22:20. `rollout status` returns once the
  old pod *objects* are deleted, not when the containers finish terminating,
  so the most connection-sensitive leg ran inside the churn window the leg
  itself creates; the second run died earlier still, on the failover leg's
  own single-shot curl. Fix: `await_gateway_settled` after every rollout the
  script triggers (script start, failover break, restore — no terminating
  pod, all Ready, then a 2s endpoint-propagation settle), and the failover
  curl now goes through the existing `gateway_request` wrapper (one home for
  the retry semantics). Cost-if-wrong: seconds of extra wait per rollout; no
  product change.
- [2026-12-09] **Ruling 5** (live-only assertion defect): the budget leg's
  deny-consumes-nothing check compared against `(nil)`, but captured
  `redis-cli` output is not a TTY, so a nil reply renders as a bare newline —
  the assertion could never pass. Product verified correct first
  (`EXISTS budget:{id}:{day}` → 0, deny books nothing). Fix: `--no-raw` on
  that GET. Cost-if-wrong: none.
- [2026-12-09] T5b smoke green (standalone run): glm + deepseek stream and
  non-stream, forced failover served and metered, rpm burst 3 admitted /
  3 denied with numeric `Retry-After` and window recovery, `$0.01`-cap
  first-request 429 with the day counter left empty, TTLs `rl=69s` /
  `budget-day=144000s`, revoke 401. Full `make deploy` re-run queued to
  exercise the post-rollout window under the settle-wait.
- [2026-12-09] **T5b complete.** Full `make deploy` green end-to-end on
  `1a06f27` — images built and loaded, USD registry rolled, both services
  rolled out, `smoke-lite` green with the three enforcement legs running
  inside a real post-rollout window (the settle-wait absorbed it; no retry
  was consumed). Failover re-verified independently of the smoke: a live
  `glm-5.3` request drew `attempt_failed upstreamStatus=429` from GLM and was
  served by deepseek (`routeReason=failover`, 200, 16 output tokens) — GLM
  was rate-limiting through the whole window and no client saw an error.
  Acceptance: `./gradlew build` green at the final commit; `make check-sdd`
  clean; golden 429/503 bodies and the golden-bytes body-fidelity tests green;
  smoke green on the deployed USD registry. **Phase 4 complete** — PR #5
  opened.
- [2026-12-09] **Whole-branch review** (the opus seat dispatch scheduled, which
  had not run when the branch finished): **3 blockers, 13 non-blockers**, all
  three blockers verified against source by the controller before acting.
  B1 — a team-monthly deny stranded the key's daily reservation: `check`
  reserved daily, the team reserve denied, `RequestAdmission` refused, `forward`
  never ran, so `adjust` — the only release path — never ran. B2 — `check` and
  `adjust` each read `clock.instant()`, so a midnight-straddling request booked
  on day D and refunded on D+1. B3 — `adjust` wrote both counters even when
  only one tier had been reserved. The per-task reviews had recorded B1 as
  "conservative, inherent" and B2 as "bounded by one estimate"; both
  characterisations were wrong. Root cause of all three going unnoticed:
  `FakeRedisClient` is stateless, so "daily reserved, then team denied" was
  inexpressible.
- [2026-12-10] **Ruling 6** (fix round 1): one two-key budget script judges
  both dimensions and returns before any write on a deny, so a refusal consumes
  nothing on either counter — the class javadoc's promise becomes true rather
  than reworded; `check` stamps once and `Allowed` carries the instant so
  `adjust` books against the counter the reservation went to; `adjust` sends
  only counters that were reserved. Plus a stateful Redis fake, a negative-token
  clamp, and a `centsToMicros` bound (an absurd cap overflowed to a negative,
  which read as *unlimited*). `RedisClient` gained `evalLongs` — additive, which
  the T1 freeze permits. Cost-if-wrong: the two-key script assumes a
  single-instance Redis (see ruling 8).
- [2026-12-10] **Ruling 7** (fix round 2, after the round-1 review found two
  more blockers): plan **before** enforcing, so an unroutable request never
  reserves — a route refusal returned 502 with the reservation stranded, the
  same class as B1; floor both counter reads at 0, because the previously
  deployed build had driven counters negative on mixed-cap policies and the
  live cluster still held six such keys (flushed); `verdict` fails closed on a
  reply code the script never writes; a negative or non-finite price is treated
  exactly as a missing price (skip, count, reservation stands — never credit,
  never silently bill zero); `BUDGET_ESTIMATE_MICROS` bounded at startup.
  **Client-visible consequence:** a request that is both over a cap and
  unroutable now answers 502 rather than 429, and an unroutable request no
  longer consumes an rpm slot.
- [2026-12-10] **Ruling 8** (fix round 3, the round-2 review's non-blockers):
  the correction and the meter are nested `try { adjust } finally { meter }` so
  neither can starve the other — a plain swap would only have moved the risk,
  since `adjustBudget` can throw on a non-Redis path; every `INCRBY` now takes
  the raw `ARGV` string instead of a Lua double (Redis formats a number passed
  to `redis.call` with `%.17g`, so a large one arrives in exponent form and is
  rejected); the estimate floor rose from 0 to 1, since 0 voids the
  estimate-then-correct gate outright; `Allowed`'s javadoc corrected (the totals
  are what the cap was judged against, not what a floored counter stores); the
  two-key script's single-instance Redis requirement recorded in the class
  javadoc — on Redis Cluster the two keys hash to different slots and every
  capped request fails closed with `CROSSSLOT`.
- [2026-12-10] **Ruling 9** (fix round 4, corrections to round 3): the
  `latencyMs` argument to `meter` is hoisted above the correction — argument
  evaluation made every usage event's latency include the Redis round trip,
  corrupting a field phase 5/6 consumes; the estimate bound's comment now claims
  only what is true (a sanity ceiling, not an exactness guarantee — the largest
  expressible cap sits 992 micros below 2^53, so "1e12 leaves headroom" was
  false); `Allowed`'s javadoc regained its unlimited-tier clause; and the price
  guard is total — `costMicrosExact` plus `Math.addExact` detect an overflowing
  term or a wrapped sum and route to `skipCorrection`, so a large finite rate
  can no longer wrap negative and credit the key.
- [2026-12-10] Known deficits carried out of the fix rounds, none blocking: no
  test in the suite executes Lua — the stateful fake models the scripts and the
  verbatim pins are change detectors, so a behavioural divergence between script
  and fake would pass (the live smoke is the only real-Redis execution, and it
  never reads `gateway_budget_adjust_failures_total`); a Redis flush mid-window
  still resets counters (P4-8); `readIntegers` accepts a nil array as an empty
  list rather than a protocol error, and allocates from an unvalidated wire
  count; a null price rate would NPE the guard (unreachable through the codec);
  `Money.MAX_CENTS`'s comment still carries the same 992-micro overstatement
  ruling 9 corrected elsewhere; `RATE.lua` and `PEXPIRE` still pass Lua numbers
  (far below the exponent threshold); in the both-throw case the correction's
  exception is suppressed and never counted.
