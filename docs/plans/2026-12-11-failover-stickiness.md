# Plan: Failover stickiness (phase 6)

```yaml
spec: 2026-12-11-failover-stickiness@0.1
criticality: T2            # inherited — routing is the availability path and the money path
implementer-tier: capable  # full repository access; decision-completeness assumed
seats:
  implementer: glm-5.3     # the phase-5 pattern (owner's dispatch env, sonnet tier)
  per-task reviewer: glm-5.3
  whole-branch reviewer: glm-5.4
# Frozen at dispatch. From that moment the execution log outranks this plan.
```

Context: the spec's six decisions become six tasks. One wire-probe task (T0,
before any coding), one registry-contract change (markers table, `ModelRegistry`
gains a component), one state-machine change (streaked close + quota backoff in
`CircuitBreaker`), one forwarder change (discard-path classification +
transition observability), one registry-data edit (MiniMax pairs, probe-gated),
one docs/gates task. **`RoutePlanner` and `Breakers` change not at all** — a
backed-off breaker denies via the existing `allows()` false branch, so
failover-only planning falls out of the machine (P6-5's planner pins are pure
tests of existing code). The breaker stays log-free; every line and counter is
emitted by the forwarder (P6-4).

## Constants — the single home for exact values

| Name | Value | Where |
|---|---|---|
| `FAILURE_THRESHOLD` | 5 (unchanged) | `CircuitBreaker` |
| `OPEN_WINDOW` | 30 s (unchanged) | `CircuitBreaker` |
| `RECOVERY_PROBES` | 3 | `CircuitBreaker` (P6-1) |
| `RECOVERY_WINDOW` | 10 min, anchored at the first successful probe | `CircuitBreaker` (P6-1) |
| `DEFAULT_QUOTA_BACKOFF` | 6 h from now, when the body carries no parseable reset | `CircuitBreaker` (P6-2) |
| `MAX_QUOTA_BACKOFF` | 24 h clamp ceiling | `CircuitBreaker` (P6-2) |
| `CLASSIFY_PREFIX_BYTES` | 4096 | `BodyPrefixes` (bounded read) |
| Counter | `gateway_breaker_transitions_total{provider,state}`, state ∈ `open`, `half-open`, `closed`, `quota-backoff` | `Metrics.breakerTransition` |
| WARN `circuit_open` | fields: `provider` — emitted on **every** transition into observable "open" (threshold, failed probe, probe-cycle return, lapsed window) | `ProviderForwarder` |
| INFO `circuit_close` | fields: `provider` | `ProviderForwarder` |
| WARN `quota_backoff` | fields: `provider`, `until` (ISO-8601, the applied instant) | `ProviderForwarder` |
| INFO `probe_result` | fields: `provider`, `outcome` (`success`/`failure`), `streak` (int), `needed` (3) | `ProviderForwarder` |
| DEBUG `quota_classify_unreadable` | fields: `provider` — prefix read failed; classified unmarked, ordinary accounting | `ProviderForwarder` |

Each counter label pairs with exactly one event name: `open`↔`circuit_open`,
`closed`↔`circuit_close`, `quota-backoff`↔`quota_backoff`,
`half-open`↔`probe_result` (the probe's own result line is the open→half-open
transition's record — the admission CAS happens inside `RoutePlanner.plan()`,
which has no logger and keeps none).

## The breaker state machine (P6-1 + P6-2, the decision in full)

Internal phases `CLOSED`, `OPEN`, `HALF_OPEN`, `QUOTA_BACKOFF`. The window
record becomes `Window(Phase phase, Instant since, int streak, Instant
recoveryAnchor, Instant backoffUntil)` — still swapped as one object by CAS, so
phase, anchors, and backoff expiry always move together (the existing
two-probes-at-once argument, extended). Invariant: `streak > 0 ⟺
recoveryAnchor != null`. Observable `state()`: `closed`; `open` while in OPEN
and `now < since+30s`; `quota-backoff` while in QUOTA_BACKOFF and `now <
backoffUntil`; `half-open` otherwise (OPEN past its window, any HALF_OPEN, or
QUOTA_BACKOFF past its expiry).

`recordSuccess()` returns the streak after this success (0 when it closed
nothing — also-closed, or absorbed); `recordQuota429(Instant bodyReset)` takes
a nullable body-carried reset and returns the applied `until` =
`bodyReset == null ? now+6h : min(max(bodyReset, now), now+24h)`.

| # | From | Event | Guard | To | Notes |
|---|---|---|---|---|---|
| 1 | CLOSED | `recordFailure` | count < 5 | CLOSED | count++ (unchanged) |
| 2 | CLOSED | `recordFailure` | count ≥ 5 | OPEN(since=now) | counts cleared; streak 0, anchor null |
| 3 | CLOSED | `recordSuccess` | — | CLOSED | count reset (unchanged) |
| 4 | CLOSED | `recordQuota429` | — | QUOTA_BACKOFF(clamped) | first occurrence, not after 5 (P6-2) |
| 5 | OPEN | `allows` | now ≥ since+30s | HALF_OPEN(since=now) | CAS; streak/anchor **carried** |
| 6 | OPEN | `allows` | now < since+30s | OPEN | denied (unchanged) |
| 7 | OPEN | `recordFailure` | — | OPEN(since=now) | failed probe re-opens; streak 0, anchor null |
| 8 | OPEN | `recordSuccess` | streak+1 < 3 and now ≤ anchor+10m | OPEN(since=now, streak+1) | anchor set to now when streak was 0 |
| 9 | OPEN | `recordSuccess` | streak+1 ≥ 3 and now ≤ anchor+10m | CLOSED | the close (P6-1) |
| 10 | OPEN | `recordSuccess` | now > anchor+10m | OPEN(since=now) | lapsed window: streak 0, anchor null; the late success itself is discarded (literal spec reading — flagged) |
| 11 | OPEN | `recordQuota429` | — | QUOTA_BACKOFF(clamped) | |
| 12 | HALF_OPEN | `allows` | now < since+30s | HALF_OPEN | denied (unchanged) |
| 13 | HALF_OPEN | `allows` | now ≥ since+30s | HALF_OPEN(since=now) | CAS; lost-probe re-arm, streak/anchor carried (unchanged mechanism) |
| 14 | HALF_OPEN | `recordFailure` | — | OPEN(since=now) | streak 0, anchor null |
| 15 | HALF_OPEN | `recordSuccess` | rows 8/9/10 | OPEN(streak+1) / CLOSED | the probe report |
| 16 | HALF_OPEN | `recordQuota429` | — | QUOTA_BACKOFF(clamped) | probe re-arms the backoff (P6-2) |
| 17 | QUOTA_BACKOFF | `allows` | now < until | QUOTA_BACKOFF | denied — plans failover-only, exactly like open |
| 18 | QUOTA_BACKOFF | `allows` | now ≥ until | HALF_OPEN(since=now) | CAS; streak 0, anchor null — fresh evidence only |
| 19 | QUOTA_BACKOFF | `recordFailure` | — | QUOTA_BACKOFF | **absorbed**: nothing demotes a backoff to a 30 s window |
| 20 | QUOTA_BACKOFF | `recordSuccess` | — | QUOTA_BACKOFF | **absorbed**: recovery evidence only at probe time (P6-2's "when the backoff elapses the ordinary half-open probe applies") |
| 21 | QUOTA_BACKOFF | `recordQuota429` | — | QUOTA_BACKOFF(re-clamped) | re-arm/extend; only reachable on the no-failover-pair path |

Rows 19/20 matter only on the no-pair "preference, never a pin" path (with a
configured pair, a backed-off provider receives no traffic and hence no
reports); they keep the backoff monotone there.

## Registry marker schema (P6-2's config-is-data home)

A new flat top-level section, mirroring `capabilities:`' per-provider map
(chosen over a nested `providers:` object — the file has no such section and
this adds no speculative structure):

```yaml
quota_429_markers:
  # Plan/balance exhaustion family, HTTP 429 — deterministic conditions that
  # heal at a billing boundary, not in 30 s. Codes documented at
  # https://docs.z.ai/api-reference/api-code; deployed shapes probed 2026-12-11
  # (T0 transcript in this plan's execution log). Deliberately absent: 1302
  # (per-minute rate) and 1305 (overloaded) — seconds-scale, ordinary breaker
  # accounting. Bare numeric codes are the default markers: robust across
  # envelope renderings; the T0 probe ruling may tighten them if the deployed
  # body carries a "code" field.
  glm: ["1113", "1308", "1309", "1310", "1311", "1313", "1314", "1315",
        "1316", "1317", "1318", "1319", "1320", "1321"]
```

Codec rules (`RegistryCodec`, problem strings exact, all collected in the one
startup exception as today):

- The section is optional as a whole; a provider absent from it simply has no
  quota classification — 429s keep today's accounting. **Fail-closed applies to
  what is present**: a present-but-worthless row is a config error. (Decision
  flagged for the controller: the spec does not mandate a per-provider row, and
  deepseek/minimax quota shapes are unprobed — a mandatory table would force
  inventing markers.)
- `quota markers for unknown provider: X` — key with no capability list
  (symmetric with `provider has no capability list`).
- `quota marker list is empty: X` — empty list, or every entry blank.
- `quota marker for X is not printable ASCII: <marker>` — echo is safe (config,
  never a credential); markers must be printable ASCII so they match against
  the leniently-decoded prefix.
- `quota marker key is not canonical lowercase: X`.
- Duplicate keys: caught by the existing strict-duplicate YAML feature.

`ModelRegistry` gains a fifth component, appended:
`Map<String, List<String>> quotaMarkers`. Ripple (pre-flight grep owed, all
swept in T1): `RegistryCodec` itself, `ModelRegistryTest` (2 sites),
`Fixtures`, `RoutePlannerTest`, `MessagesHandlerBudgetAdjustTest` (3),
`ModelsHandlerTest`, `MessagesHandlerUsagePublishTest`.

## Task T0 — wire probes (before any coding; no product code)

Every transcript lands in this plan's execution log as **shapes only**: status,
field names, code values, message templates — ids and timestamps redacted; the
key never in a file, a log, or a transcript. The GLM key is read into a shell
variable straight from the secret and never echoed.

**A — 1302 rate family (live, triggerable by bursting).** From the
workstation: fire concurrent minimal requests directly at
`https://open.bigmodel.cn/api/anthropic/v1/messages` (direct, not through the
gateway — the forwarder discards 429 bodies today, so the raw shape is only
capturable before classification exists):

```bash
KEY=$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.glm-api-key}' | base64 -d)
mkdir -p /tmp/p6-probe && rm -f /tmp/p6-probe/*
for i in $(seq 1 24); do
  curl -sS -o "/tmp/p6-probe/rate-$i.body" -w '%{http_code}\n' \
    "https://open.bigmodel.cn/api/anthropic/v1/messages" \
    -H "authorization: Bearer $KEY" -H "content-type: application/json" \
    -H "anthropic-version: 2023-06-01" \
    -d '{"model":"glm-5.3-flash","max_tokens":1,"messages":[{"role":"user","content":"hi"}]}' \
    > "/tmp/p6-probe/rate-$i.code" &
done; wait
cat /tmp/p6-probe/*.code | sort | uniq -c   # escalate 24 -> 48 -> 96 until a 429 appears
```

Cost is pennies (flash tier, `max_tokens: 1`). Success: ≥ 1 captured 429 body
with its code (expected 1302). Artifact: execution-log entry + the frozen
fixture string for T1/T3 tests.

**B — 1113 quota family.** B1 (live attempt): same loop with
`"model":"glm-5v-turbo"` ×3 — the model is off the plan (registry history,
2026-10-29), so a plan-family 429 (documented 1311) is expected on demand;
capture as in A. B2 (constraint): 1113 (balance exhaustion) is **not
triggerable on demand** — it needs an exhausted plan/balance. Fixture from the
documented shape — `{"error":{"code":"1113","message":"Insufficient balance or
no resource package. Please recharge."}}` — re-rendered in whatever envelope
A/B1 actually observed on the deployed endpoint (same endpoint, same error
pipeline). This plan proposes that fixture; the controller's approval pins the
ruling (not live-verified — the only fixture family that is not).

**C — P6-6 live gate.** C1: through the **deployed gateway** (the smoke's
ephemeral-key idiom: create team + key via the admin API, then POST
`$BASE/v1/messages`): `{"model":"deepseek-v4-pro","max_tokens":64,
"thinking":{"type":"enabled","budget_tokens":32},"messages":[{"role":"user",
"content":"Reply with exactly: OK"}]}` — assert HTTP 200 and
`usage.output_tokens > 0`. Artifact: execution-log entry (requestId, status,
usage numbers). **Gate: T4's MiniMax pairs do not land unless C1 is green.**
C2 (corroboration, one request): a thinking-disabled body
(`"thinking":{"type":"disabled"}`, model `MiniMax-M4`) directly at
`https://api.minimax.cn/anthropic/v1/messages` — expect a **400** (refused by
MiniMax itself, non-retryable, never reaching any failover). Needs the MiniMax
key: the cluster secret does not carry one (`provider_not_configured` today);
the owner supplies it for the probe, or C2 is logged not-run and P6-6's
rationale stands on the 2026-12-10 live-verified record. Flagged for the
controller either way.

T0 also freezes: which marker rendering the deployed bodies carry (bare code
vs `"code":"..."`), the reset-time format for `ResetTime` (candidates below),
and the marker list itself. Exit: all transcripts logged, then T1 dispatches.

## Task T1 — registry contract, codec, and the pure classifiers

**Contract:** `ModelRegistry` +`Map<String, List<String>> quotaMarkers`
(appended); `RegistryCodec.parseQuotaMarkers` with the rules above.

**New `gateway/src/main/java/llm/gateway/route/QuotaMarkers.java`** — an
immutable wrapper over one provider's marker list;
`static QuotaMarkers none()`; `boolean matches(String bodyPrefix)` — true when
any marker is contained in the prefix (OR). Pure, no I/O.

**New `gateway/src/main/java/llm/gateway/route/ResetTime.java`** —
`static Optional<Instant> in(String bodyPrefix)`: scans for the first
parseable reset timestamp. Accepted renderings (the probe freezes which the
deployed body carries; adding the observed one is a logged ruling, not a plan
deviation): ISO-8601 offset date-time (`2026-12-12T00:00:00+08:00`), and z.ai
flush style (`2026-12-12 00:00 +0800`). A zone-less rendering
(`2026-12-12 00:00`) parses as Asia/Shanghai — the provider's documented reset
boundary; the 24 h clamp bounds a wrong zone to a day (pre-authorized ruling).
No defaulting here: the 6 h default and the clamp live in the breaker.

**New `gateway/src/main/java/llm/gateway/route/BodyPrefixes.java`** —
`static String read(InputStream in, int maxBytes) throws IOException`: reads at
most `maxBytes`, decodes UTF-8 leniently (replace, never throw), **closes
nothing** (the caller owns the close — the discard path's existing
connection-release).

**Pins (13):** codec parses the section and `quotaMarkers()` carries it; a
registry with no section parses to an empty map; unknown provider named and
rejected; empty/blank list named and rejected; non-printable-ASCII marker named
and rejected (marker echoed); non-lowercase key rejected;
`QuotaMarkers` matches the quota fixture, does not match the 1302 fixture, does
not match an unmarked body; `ResetTime` extracts the ISO-offset rendering and
the flush-style rendering, empty for a body without one; `BodyPrefixes` reads
at most `CLASSIFY_PREFIX_BYTES` from a 1 MiB stream (assert exact byte count
consumed — the bounded read neither hangs nor buffers unboundedly). Fixtures
are T0's frozen shapes (the 1113 fixture per ruling B2).

## Task T2 — the breaker state machine

`CircuitBreaker` reworked to the transition table above; `Breakers`,
`RoutePlanner` untouched. `recordSuccess()` returns the streak;
`recordQuota429(Instant bodyReset)` returns the applied until.

**Pins (16 new; 6 of the 7 existing `CircuitBreakerTest` pins stay green
unchanged — open at 5, window exactly 30 s, one probe, failed-probe re-open,
lost-probe re-arm, interleaved-success, concurrent single-probe). The seventh,
`successfulProbeClosesTheCircuit`, pins today's one-probe close and is
**rewritten in this task to its inverse** (`oneSuccessfulProbeDoesNotClose`) —
P6-1 inverts the pinned behavior, and the inverted test must land with the
machine, never after:** one
successful probe does **not** close (state returns open, `allows()` false);
three consecutive probe successes within the window close; a flapping upstream
(success, fail, success, …) never closes across ≥ 6 cycles; a third success
past `anchor+10min` resets the streak (still open; the next three close); a
failed probe after two successes resets the streak; the first quota-marked 429
from closed enters backoff (not after 5); an honored reset (`+2h`) denies at
`+1h` and admits a probe at `+2h`; a `+48h` reset clamps to exactly 24 h; a
null reset yields 6 h; a past-dated reset admits a probe immediately; a
quota-429 on the post-backoff probe re-arms; three successes after backoff
close; ordinary failure and success during backoff are absorbed (until
unchanged); `state()` reports `quota-backoff` during and `half-open` after
expiry; `recordSuccess` returns 1, 2, 3 across the closing cycle.

## Task T3 — the forwarder: classification and observability

`ProviderForwarder` constructor becomes
`(ProviderClient client, Breakers breakers, Map<String, List<String>> quotaMarkers, Metrics metrics)`
(markers precomputed to `QuotaMarkers` per provider). The one wiring change is
inside `MessagesHandler`'s constructor:
`new ProviderForwarder(client, breakers, registry.quotaMarkers(), metrics)` —
both args are already fields there. `GatewayConfig.registry()`'s
`registry_loaded` line gains `"quotaMarkedProviders", registry.quotaMarkers().size()`
(the only `GatewayConfig` touch).

**Discard path** (retryable and not the last attempt): when the status is 429,
`BodyPrefixes.read(result.body(), CLASSIFY_PREFIX_BYTES)` (try/catch → DEBUG
`quota_classify_unreadable`, classified unmarked), then close the body, then:
`QuotaMarkers.matches` → `ResetTime.in` → `recordQuota429` (replaces
`reportFailure` for this hop); else `reportFailure` as today (rate-shaped and
unmarked keep ordinary accounting). Non-429 retryables close the body and
report failure exactly as today. **The terminal 429 (last attempt) is never
read or buffered** — it passes through verbatim and reports failure only.

**Reporting:** `reportFailure`/`reportSuccess`/the new quota report each
snapshot `state()` before and after the record call. `before ≠ after` →
`metrics.breakerTransition(provider, after)` + the after-state's one line
(`circuit_open` WARN / `circuit_close` INFO / `quota_backoff` WARN with
`until`). `before == "half-open"` → this report was the probe:
`metrics.breakerTransition(provider, "half-open")` + INFO `probe_result`
(`outcome`, `streak` from `recordSuccess`'s return, `needed` 3; failure →
`outcome":"failure"`, streak reset by the machine). `Metrics.render()` gains
`# TYPE gateway_breaker_transitions_total counter`. A lost probe (no report)
undercounts `half-open` — unobservable at the forwarder by construction;
noted, accepted.

**Pins (9):** a quota-bodied 429 on the discard path yields one
`quota_backoff` WARN (until = parsed reset), the counter increment, and a
backed-off breaker — the next plan is failover-only; a 1302-shaped 429 keeps
ordinary accounting (one failure toward 5, no backoff); a 429 from a provider
with no marker row keeps ordinary accounting; a terminal 429 with no usable
pair passes through byte-identical and opens nothing early; driving
open → 3 probe cycles → close (direct `ProviderForwarder` construction,
MutableClock `Breakers`, `LogCapture`, real `Metrics`) yields exactly
`{open: 3, half-open: 3, closed: 1}` — threshold open + two partial-success
returns; three probe admissions; one close — one transition line per
increment, and `probe_result` lines carrying 1-of-3, 2-of-3, 3-of-3 in order;
`probe_result` after a failed probe reads `outcome":"failure"`; end-to-end
(`GatewayRoutingTest` idiom, `Fixtures` gained a
`registryWithQuotaMarkers(Map)` overload): glm serves the quota body, deepseek
serves 200, the client sees 200, and glm's capture count freezes on the second
request; the DEBUG unreadable line fires on a throwing body stream and the
request still fails over. `Fixtures.registry()` passes `Map.of()` (the 5-arg
sweep).

## Task T4 — planner pins and the registry edit (gated on T0-C1)

**Pins (7):** `RoutePlannerTest`: a quota-backed-off home plans the failover
pair as the only attempt, exactly as an open circuit does (drive via
`recordQuota429` directly); backoff with no failover pair still routes home;
a fresh `Breakers` (post-restart state) plans home first. One
admission-level pin: `RequestAdmission` admits a request whose home breaker is
backed-off, with a strict `FakeRedisClient` scripted with exactly the
enforcement replies — any route-path Redis call consumes an unscripted reply
and fails the test (zero round-trips beyond enforcement; P6-5).
`ModelRegistryTest.fleetRegistryFileHoldsItsInvariants`: version pinned to the
new `2026-12-11.1`; both new pairs resolve
(`minimax-m4 → deepseek-v4-pro`, `minimax-m3.1-flash → deepseek-flash`);
`quotaMarkers()` carries a non-empty glm row (guards silent marker deletion —
the visibility half of the fail-closed ruling).

**The edit (`model-registry/registry.yaml`):** the MiniMax rows gain their
pairs; the "manual selection only" comment block is rewritten to the new
stance — MiniMax homes fail over to DeepSeek (live-probed 2026-12-11, T0-C1);
GLM→MiniMax stays manual-only (the thinking-disabled 400 hazard is that
direction's); a thinking-disabled body is refused by MiniMax itself before any
failover could move it. The marker block above lands. Version
`2026-12-10.1` → `2026-12-11.1`. Note: with no `MINIMAX_API_KEY` in the
cluster secret the new pairs are inert (unconfigured home still refuses,
fail-closed) — the pairs matter when the key ships.

## Task T5 — docs, gates, deploy prep

- README: the routing/failover section describes sticky recovery (3-of-3
  within 10 min) and quota backoff (first marked 429, [0,24h]/+6h); the
  MiniMax section drops "no failover pair" for the new pairs and keeps the
  GLM→MiniMax manual-only warning; the observability section lists
  `gateway_breaker_transitions_total` and the four event names. (The spec text
  itself is silent on README — this task is the controller's directive,
  matching the phase-5 catch-up pattern.)
- `smoke-lite.sh`: the metrics leg additionally greps
  `^# TYPE gateway_breaker_transitions_total counter$`. No quota-backoff leg:
  forcing one needs an in-cluster 429 fake, judged out of proportion to the
  deterministic T3/T4 pins; live observation is the owner's `kubectl logs` /
  `/metrics`, documented in README (decision flagged).
- Gates: `./gradlew build` green; coverage ≥ 80%; golden bytes, `NoRawPrint`,
  `make check-sdd` clean. Deploy + `make smoke-lite` remain the controller's,
  after whole-branch review (phase-5 shape) — and the owner's session routes
  through this gateway, so the deploy cuts it; the controller schedules.

## Sequencing constraints

T0 → T1 → T2 → T3 → T4 → T5 strict order (T1/T2 are logically independent but
the sweep ordering keeps every boundary compiling). Conflict-scan rows:

- `ModelRegistry` goes 4-arg → 5-arg in T1; all nine construction sites
  (enumerated above) sweep in T1 — nothing downstream constructs it.
- `CircuitBreaker.recordSuccess` gains its return in T2; only T3 reads it.
- `ProviderForwarder`'s constructor changes in T3; the only call site is
  `MessagesHandler`'s constructor (its own signature is unchanged, so
  `GatewayRoutingTest`/`GatewayStreamingTest`/the debug-bodies tests construct
  `MessagesHandler` unaffected).
- **Other-seat overlap (in-flight debug-body logging):** T3 touches
  `MessagesHandler` (one line, the `ProviderForwarder` construction) and
  `GatewayConfig` (one log-line field). Phase 6 lands after the debug-bodies
  branch merges, or these two one-liners rebase trivially — the controller
  sequences the seats. No other file overlaps.
- `ModelRegistryTest`'s version pin goes red in T4 by design; the bump and the
  pin change land in the same task.
- T4 is gated on T0-C1 (the probe transcript predates the registry edit).

## Acceptance criteria

- Every task boundary: `./gradlew build` green.
- The spec's falsifiers all have pins: P6-1 flap/window (T2), P6-2
  classification/backoff/re-arm (T1+T2+T3), P6-5 planner/zero-Redis (T4),
  P6-4 counters/lines (T3), P6-6 probe transcript + pair pins (T0+T4).
- Unchanged gates green: golden bytes, NoRawPrint, coverage ≥ 80%.
- No changes to `RoutePlanner`, `Breakers`, `llm.gateway.redis`,
  `llm.gateway.body` (the other seat's files), or any control-plane code.
- T0 artifacts (shapes-only transcripts) recorded before T1 dispatch.

## Execution log (working state)

- [2026-12-11] Plan written from spec `2026-12-11-failover-stickiness@0.1`
  (read from `phase6-spec`). Awaiting plan approval, then T0 dispatch.

## Execution log

- [2026-12-11] **Plan approved (Jay); T0 dispatched.** Two owner rulings on
  the probe questions: (A) the z.ai 1113 quota body is not triggerable on
  demand — superseded by the owner's note that MiniMax is currently
  returning 429s, so T0 captures a real MiniMax quota-429 body as live
  evidence (a MiniMax marker row becomes evidence-based, not invented; the
  glm 1113 fixture stays documented-shape inside the live-observed envelope
  unless a real one appears); (B) probe C2 skipped — the MiniMax
  thinking-disabled 400 is already known from the 2026-12-10 verification.
  Six controller dispositions on the plan seat's flags, all endorsed:
  absent marker row = ordinary 429 accounting (a mandatory table would
  invent markers for unprobed providers); a success after the recovery
  window lapses is discarded, not re-anchored; success/failure during quota
  backoff is absorbed (only the probe at expiry is evidence); the half-open
  counter increments at the probe's report, so lost probes undercount by
  construction; markers are bare numeric codes by default (the probe may
  tighten them); README work folds into T5 and no quota-backoff smoke leg
  (an in-cluster 429 fake judged out of proportion to what unit pins
  already prove).
- [2026-12-11] **T0 wire probes executed (T0 seat).** Shapes-only transcript;
  provider keys read from `llm-secrets` into shell vars, never echoed, never
  in any artifact.

  **A — GLM 1302 rate family (live; 24-concurrent `max_tokens:1` burst,
  `glm-5.3-flash`, direct at `https://open.bigmodel.cn/api/anthropic/v1/messages`):
  10x200, 14x429; all 14 bodies byte-identical modulo trace id.** Verbatim
  (frozen fixture for T1/T3; one of fourteen):
  `{"type":"error","error":{"type":"rate_limit_error","code":"1302","message":"[1302][您的账户已达到速率限制，请您控制请求频率][20261211212027e3a81afbbf814c99]"},"request_id":"20261211212027e3a81afbbf814c99"}`
  Envelope: Anthropic-style `{"type":"error","error":{type,code,message},"request_id"}`.
  The code renders twice — dedicated string field `"code":"1302"` and bracketed
  `[1302]` in the message — so bare numeric markers match either rendering
  (ruling B below). No reset timestamp: the message's trailing bracket is a
  compact trace id (`20261211hhmmss…`), not a time; none of `ResetTime`'s
  accepted renderings parse it, and T1 should keep a 1302-shaped negative
  fixture for `ResetTime`. Heals immediately — 3 sequential requests seconds
  after the burst: 3x200. Seconds-scale: 1302 stays off the marker list, as
  planned.

  **MiniMax live 429 (owner-reported): real but rate-shaped, and M4-only.**
  Sequential x3 per model (`MiniMax-M4`, `MiniMax-M3.1-Flash`, `max_tokens:1`,
  thinking not disabled): 6x200. M4 burst 96-concurrent: 69x200, 27x429, all
  27 byte-identical modulo request_id. Verbatim (one of twenty-seven):
  `{"type":"error","error":{"type":"rate_limit_error","message":"已达到 Token Plan 速率限制：请升级 Token Plan 套餐或切换为按量付费 API 使用。 (2062)"},"request_id":"076b2b36f0ba96c353c49b15e2b80281"}`
  Differences vs GLM: no `code` field — the numeric code rides the message
  tail as ` (2062)`; no reset info. M3.1-Flash burst 96: 96x200, no 429 at
  all. Heals immediately — 3 sequential post-burst M4 requests: 3x200. MiniMax
  docs (platform.minimax.io/docs/api-reference/errorcode) define 2062 as "M
  Plan rate limit reached"; community reports tie the same code to a rolling
  multi-hour plan window — one code, at least two conditions, only the
  seconds-scale one live-verified. Success bodies additionally carry a native
  `"base_resp":{"status_code":0,"status_msg":""}` inside the Anthropic shape;
  the error body does not use `base_resp`.

  **C1 — P6-6 gate (deployed gateway): GREEN.** Ephemeral team + key (models
  `["deepseek-v4-pro"]`) minted via the admin API; POST `:30080/v1/messages`
  with `thinking` enabled (`budget_tokens:32`, `max_tokens:64`) → HTTP 200,
  response id `e5e2cc3b-97c0-44b0-a171-ff6cff166836`, usage: input 88, output
  12 (`output_tokens_details.thinking_tokens`: 10), a `thinking` content block
  present, `stop_reason":"end_turn"`. DeepSeek accepts a thinking-enabled
  Anthropic body end-to-end — the T4 MiniMax pairs gate is open. Ephemeral key
  revoked (DELETE → 200).

  **B2 — 1113 fixture rendering (documented shape, no live trigger).** Inside
  the envelope A live-observed, the documented body renders as
  `{"type":"error","error":{"type":"rate_limit_error","code":"1113","message":"Insufficient balance or no resource package. Please recharge."},"request_id":"…"}`.
  `error.code` is the string field A verified (`"code":"1113"`), so bare marker
  `1113` matches. `error.type` is the one field not doc-verified for the quota
  family (A's 1302 carries `rate_limit_error`; both are 429s, and markers do
  not key on it). No reset timestamp in the documented shape — the 6 h default
  + clamp path applies.

  **T0 rulings.** (a) No `minimax` marker row: the only live MiniMax 429 (2062)
  heals in seconds — ordinary breaker accounting — and a bare `2062` marker
  would misroute that variant into the no-reset-info 6 h default; a distinct
  quota shape was not elicitable (docs + community suggest the same code also
  covers multi-hour plan exhaustion — if the controller overrides, the only
  live-evidenced value is `2062`, substring-matching `(2062)`). (b) The GLM
  envelope confirms bare-code markers: the deployed body carries the code both
  as `"code":"<n>"` and bracketed in the message; the `glm` row's bare strings
  stand. (c) C1 green — T4's MiniMax failover pairs may land.

- [2026-12-11] T0 verdict accepted; **T1 dispatched.** The controller
  endorses all three probe rulings, including (a): no minimax marker row —
  the 2062 ambiguity (one code, seconds-scale and multi-hour variants) is
  exactly the case the plan's absent-row disposition exists for; a marker
  that cannot distinguish them would turn a healing rate limit into a 6 h
  parking. If a distinct MiniMax quota shape is ever elicited live, the row
  is a one-line registry edit with its own evidence. The 1302-shaped
  negative fixture (trace-id bracket must not parse as a reset time) is
  added to T1's pin list.

- [2026-12-11] **P6-2 redesigned by ruling (Jay); T1 reverted.** The owner
  challenged the marker design through the T1 seat and ruled for a
  status-only escalating 429 backoff (30 s → 1 m → 5 m → 30 m → 6 h cap on
  consecutive 429s; streak survives non-429 failures; any success resets;
  probe at expiry). Spec amended to 0.2; T1's marker machinery (registry
  section, codec rules, ModelRegistry 5th component, QuotaMarkers,
  ResetTime, BodyPrefixes, 9-site sweep) reverted whole in a47f572 — the
  red-green history makes the revert a single clean commit. The controller
  endorsed: the marker table's only edge was parking on the first quota
  429 rather than after ~4–5 flaps absorbed by the failover pair, and that
  edge cost 14 mostly-unobserved codes that rot, a substring false-positive
  path, and a registry contract change. Manual resume ruled as the
  operator's existing lever: a gateway rollout restart clears in-process
  backoff on both replicas; a dedicated admin reset endpoint stays walled
  as deferred. T2 re-dispatched under the new shape (P6-1, P6-6, P6-4
  unchanged; P6-4's fourth state renames to `backoff`).

- [2026-12-11] **Spec 0.3 — cap retuned, admin reset ruled in.** The owner
  walked the subscription's real quota shape (weekly reset, 2–3-day waits
  when up; a 5-hour cap inside the week): probes are near-free absorbed hops
  while overshoot burns prepaid-GLM-vs-marginal-DeepSeek money, so the cap
  drops to 30 m (30 s → 2 m → 10 m → 30 m, steady 30 m probing). Restart
  ruled too blunt as a manual resume; P6-7 adds GET /admin/breakers and
  POST /admin/breakers/{provider}/reset on the gateway, admin-token auth,
  per-pod with a two-curl runbook. T2 re-dispatched (breaker: P6-1 +
  escalation + reset()/snapshot hooks); T3 gains the endpoints and auth
  wiring; T4 additionally fixes the registry header's now-falsified "GLM
  never reports cache_read" comment (live evidence: 8 832 cache-read tokens
  once cache_control rides, 2026-12-11).

- [2026-12-11] **T2 complete, verified, committed.** One-file diff
  (CircuitBreaker + test), zero production ripple: the no-arg
  recordFailure() is retained for dial failures, so 429 parking activates
  only when T3 passes statuses through — the ripple sweep came to zero.
  State machine: phases CLOSED/OPEN/HALF_OPEN/BACKOFF as one CAS-swapped
  State with invariants (streak>0 ⟺ anchor set; backoffUntil ⟺ BACKOFF);
  schedule 30 s/2 m/10 m/30 m-steady as named constants; 429 streak
  survives non-429 failures; mid-park outcomes absorbed; expiry probe
  fresh (streak 0). reset() clears everything; snapshot() renders the four
  states for T3's GET. 21 pins (6 pre-existing kept green;
  successfulProbeClosesTheCircuit rewritten to its P6-1 inverse), one
  compile-red batch observed covering all new pins. Controller verified
  scope, API surface, and build first-hand. Per-task review rides with T3.

- [2026-12-11] **T3 complete, verified, committed; T2 per-task review
  clean.** Review found no blockers; its findings folded mid-flight: the
  false circuit_close (one probe success no longer closes — transitions
  now derive from before/after snapshots at the forwarder's report sites),
  RequestLogTraceTest's stale pin rewritten
  (aFailedProbeReopensAndThreeSuccessesClose), the boundary pin added by
  the controller (third success exactly at anchor+10 m closes — the
  window is inclusive), and the recordFailure() javadoc was found already
  carrying the absorption clause. Controller dispositions on T3's flagged
  choices: event name `backoff` endorsed (a status-only design must not
  claim quota knowledge); one admin request line per endpoint hit endorsed
  (AGENTS rule 13 — the line is the audit trail, the gateway has no audit
  store); the named unobservable transitions (lost-probe undercount,
  admin-reset not counted as recovery evidence, concurrent-report merging)
  accepted as best-effort at this criticality; reset()'s three-writes
  deviation accepted and recorded (operator POST racing an in-flight
  report within microseconds; visible only as a wrong next slot). Spec
  testing-expectations drift (a leftover "6 h cap") fixed. Infra: the
  gateway test worker's default 512 m heap now OOM-kills the grown suite
  under JaCoCo (task-level EOFException, no test failure) — maxHeapSize
  raised to 1 g in the gateway module; control-plane left at default for
  want of evidence. The T2 log entry's "zero production ripple" corrected
  by this entry: no production CODE changed, but the stale circuit_close
  logging was behaviorally wrong until this task landed.

- [2026-12-11] **T4 complete, verified, committed.** Planner pins green at
  birth and stated as such (backoff plans failover-only through the
  existing allows() branch; no-pair routes home; fresh breakers plan home —
  in-process state pinned; zero Redis round-trips on the route path at
  admission level, placed in GatewayRoutingTest where the server-boot
  idiom lives). Registry 2026-12-11.1: MiniMax rows gain their DeepSeek
  pairs behind the C1 probe evidence, the comment block states both
  directions' stance; the header's "GLM never reports cache_read" sentence
  rewritten to the observed truth (reports on cache hits; requires the
  client's cache_control; 8 832 tokens observed 2026-12-11, 3-of-33
  sampling). README routing table follows. The version-assertion pin was
  red at birth (2026-12-11.1 vs the file), the pair assertions reached and
  green after the edit.

- [2026-12-11] **T4 review clean; one truthfulness fix landed.** The
  failover-body walk confirmed the pairs safe (two attempts structural,
  thinking-disabled 400 non-retryable and verbatim, the new targets were
  already failover destinations). The review caught the corrected
  cache_read comment overclaiming in reverse — "cache hits require
  cache_control" contradicts the October dialect evidence (52/74 hits,
  zero cache_control; caching is prefix-automatic server-side) — the
  sentence now states both sides honestly. Spec P6-6's rationale dropped
  its stale quota-classification wording. Pin-fidelity note recorded: the
  zero-Redis-route-path pin shipped with an unlimited key (route-path-zero
  absent enforcement) rather than the plan's limited key
  (zero-beyond-enforcement); the named claim holds, the stronger variant
  remains unpinned.

- [2026-12-11] **T5 complete; all five tasks landed.** README's breaker
  paragraph now states the three-probe recovery, the escalating backoff,
  and the admin endpoints in plain words; the Observability event list
  gains the phase-6 names. The smoke's transition-counter leg was reshaped
  on a corrected premise (one failure does not open a breaker — the
  threshold is five): pin one non-terminating replica, port-forward to it,
  fire five sequential glm requests (each must still answer 200 via
  failover), scrape THAT replica's /metrics through the tunnel, require a
  labeled sample line. Sequential on purpose — the ephemeral key's $1.00
  daily cap and $0.20 reservations could deny a concurrent burst before it
  reaches glm. Compound EXIT trap restores the glm URL and the tunnel.
  Gates: make check-sdd clean, ./gradlew clean build 434 tests 0 failures
  across modules. Deploy overlay verified carrying the admin token. T5
  declined running smoke-lite itself: the deploy window is the
  controller's, and the dead-URL leg would cut the owner's live session.

- [2026-12-11] **Whole-branch review (glm-5.4): no blockers.** 434 tests
  re-run clean, check-sdd green. Money path and starvation hunted hardest:
  a parked provider can never starve (preference-never-pin, failover-only
  or home when pairless), a failover request is priced at the serving hop,
  enforcement counters untouched. Reset races restated as bounded
  best-effort (wrong next slot for one cycle; a swallowed probe line) with
  no torn snapshot and no impossible GET state. Security: constant-time
  auth, 401 before 404, blank token fail-closed, virtual keys never reach
  admin routes. Revert pair clean — no marker/classifier residue. Smoke
  arithmetic sound (sequential burst, worst-case $0.40 vs the $1.00 cap).
  Two surviving "quota backoff" phrases fixed; P6-7 documents the
  streak-on-open rendering. The new smoke breaker-leg metric assertion
  remains an unexercised falsifier until its first cluster run — the
  deploy is the live test.

- [2026-12-12] **T2 approval (Jay)** on the whole-branch seat's restated
  claim; approve-and-deploy. Deploy dispatched by the controller; the
  smoke's breaker-counter leg gets its first cluster execution.

- [2026-12-12] **Deployed; smoke green on the third run — two defects in
  the leg's first cluster executions, both named by the unexercised-
  falsifier rule.** (1) The hardcoded local port 18080 is bound on this
  host by a stale genie kind cluster's port mapping; the tunnel died into
  its /dev/null redirect. kubectl now picks an ephemeral port, parsed from
  its output, with a dead-process check that names the failure. (2) The
  port-parse grep's no-match exit killed the script silently under
  set -euo pipefail on the first poll iteration; guarded with || true.
  Final run: every leg green — breaker counter exposed on the pinned
  replica, ledger rows stamped registry 2026-12-11.1, failover metered.
